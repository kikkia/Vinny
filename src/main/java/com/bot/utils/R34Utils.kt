package com.bot.utils

import com.bot.caching.R34Cache
import com.bot.exceptions.newstyle.UserVisibleException
import com.bot.metrics.MetricsManager
import com.bot.models.enums.R34Provider
import com.bot.utils.TheGreatCCPFilter.Companion.containsNoNoTags
import org.apache.http.HttpResponse
import org.apache.http.client.ClientProtocolException
import org.apache.http.client.ResponseHandler
import org.apache.http.client.config.RequestConfig
import org.apache.http.client.methods.HttpGet
import org.apache.http.client.utils.URIBuilder
import org.apache.http.impl.client.CloseableHttpClient
import org.apache.http.impl.client.HttpClients
import org.apache.http.impl.conn.PoolingHttpClientConnectionManager
import org.apache.http.util.EntityUtils
import org.json.JSONArray
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.regex.Pattern
import java.util.stream.Collectors

class R34Utils {

    companion object {
        val random = java.util.Random(System.currentTimeMillis())
        val cache by lazy { R34Cache.getInstance() }
        val metricsManager by lazy { MetricsManager.instance }
        val logger by lazy { Logger(this.javaClass.getSimpleName()) }
        val xxApiKey by lazy { VinnyConfig.instance().thirdPartyConfig?.r34ApiKey }
        val xxUserId by lazy { VinnyConfig.instance().thirdPartyConfig?.r34UserId }

        private const val PAHEAL_MAX_TAGS = 3

        private val searchClient: CloseableHttpClient by lazy { buildPooledClient(4) }
        private val autocompleteClient: CloseableHttpClient by lazy { buildPooledClient(2) }

        private fun buildPooledClient(timeoutSeconds: Int): CloseableHttpClient {
            val timeoutMs = timeoutSeconds * 1000
            val config = RequestConfig.custom()
                .setConnectTimeout(timeoutMs)
                .setConnectionRequestTimeout(timeoutMs)
                .setSocketTimeout(timeoutMs)
                .build()
            val connectionManager = PoolingHttpClientConnectionManager().apply {
                maxTotal = 20
                defaultMaxPerRoute = 10
            }
            return HttpClients.custom()
                .setConnectionManager(connectionManager)
                .setDefaultRequestConfig(config)
                .build()
        }

        @JvmStatic
        fun getPostForSearch(query: String): String {
            if (normalizeTags(query).isEmpty()) {
                throw UserVisibleException("NO_RESULTS_FOUND")
            }
            val cacheKey = normalizeTags(query).joinToString("+").ifBlank { query.trim() }
            var imageUrls: MutableList<String>? = cache.get(cacheKey)
            try {
                if (imageUrls == null) {
                    imageUrls = ArrayList()
                    imageUrls.addAll(getImageURLFromSearch(buildXXUrl(query), R34Provider.XXX))
                    imageUrls.addAll(getImageURLFromSearch(buildBooruUrl(query), R34Provider.YANDERE))
                    val pahealUrl = buildPahealUrl(query)
                    if (pahealUrl != null) {
                        imageUrls.addAll(getImageURLFromSearch(pahealUrl, R34Provider.PAHEAL))
                    }
                    if (imageUrls.isNotEmpty()) {
                        cache.put(cacheKey, imageUrls)
                    }
                }
                if (imageUrls.isEmpty()) {
                    throw UserVisibleException("NO_RESULTS_FOUND")
                }
                return imageUrls[random.nextInt(imageUrls.size)]
            } catch (e: UserVisibleException) {
                throw e
            } catch (e: Exception) {
                if (imageUrls.isNullOrEmpty()) {
                    logger.severe("Something went wrong getting r34 post: ", e)
                    throw RuntimeException("Failed to fetch any r34")
                } else {
                    logger.warning("Failed to get some r34 posts, but some exist... Attempting to send them", e)
                    cache.put(cacheKey, imageUrls)
                    return imageUrls[random.nextInt(imageUrls.size)]
                }
            }
        }

        private fun getImageURLFromSearch(url: String, provider: R34Provider): List<String> {
            metricsManager!!.markR34Request(provider)

            try {
                val get = HttpGet(url)
                val responseHandler = ResponseHandler { response: HttpResponse ->
                    val status = response.statusLine.statusCode
                    if (status in 200..299) {
                        val entity = response.entity
                        return@ResponseHandler if (entity != null) EntityUtils.toString(entity, StandardCharsets.UTF_8) else null
                    } else {
                        throw ClientProtocolException("Unexpected response status: $status")
                    }
                }
                val responseBody = searchClient.execute(get, responseHandler)
                if (responseBody.isNullOrBlank()) {
                    metricsManager!!.markR34Response(provider, true)
                    metricsManager!!.markR34ResponseSize(provider, 0)
                    return emptyList()
                }

                // Regex the returned xml and get all links different regex based on source
                val expression = if (provider == R34Provider.PAHEAL)
                    Pattern.compile("(<media:content url=)\"([\\s\\S]*?)\"\\/>")
                else
                    Pattern.compile("(sample_url)=[\"']?((?:.(?![\"']?\\s+(?:\\S+)=|[>\"']))+.)[\"']?")
                val matcher = expression.matcher(responseBody)
                var possibleLinks: MutableList<String> = java.util.ArrayList()

                while (matcher.find()) {
                    // Look for mp4 and change subdomain to allow for embedding
                    var link = matcher.group(2)
                    if (link.contains(".mp4") && link.contains("api-cdn.rule34.xxx")) {
                        link = link.replace("api-cdn.rule", "api-cdn-mp4.rule")
                    }
                    possibleLinks.add(link)
                }

                // Some URLs contain post tags, scan URLs for things banned on discord
                possibleLinks = possibleLinks.stream().filter { it: String? ->
                    !containsNoNoTags(
                        it!!
                    )
                }
                    .collect(Collectors.toList())
                metricsManager!!.markR34Response(provider, true)
                metricsManager!!.markR34ResponseSize(provider, possibleLinks.size.toLong())
                return possibleLinks
            } catch (e: java.lang.Exception) {
                metricsManager!!.markR34Response(provider, false)
                logger.warning("Failed to fetch r34 posts for provider: ${provider.name}", e)
                return java.util.ArrayList()
            }
        }

        @JvmStatic
        fun getAutocomplete(input: String): List<Pair<String, String>> {
            if (input.isBlank()) {
                return emptyList()
            }
            val url = buildAutocompleteUrl(input)
            val request = HttpGet(url)
            request.setHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/91.0.4472.124 Safari/537.36 Firefox/91.0")

            autocompleteClient.execute(request).use { response ->
                if (response.statusLine.statusCode == 200) {
                    val entity = response.entity ?: return emptyList()
                    val responseBody = EntityUtils.toString(entity, StandardCharsets.UTF_8)
                    if (responseBody.isBlank()) {
                        return emptyList()
                    }
                    val jsonArray = JSONArray(responseBody)

                    return (0 until jsonArray.length()).map { index ->
                        val jsonObject = jsonArray.getJSONObject(index)
                        val label = jsonObject.getString("label")
                        val value = jsonObject.getString("value")
                        label to value
                    }
                } else {
                    throw Exception("Request failed: ${response.statusLine}")
                }
            }
        }

        @JvmStatic
        fun normalizeTags(raw: String): List<String> {
            return raw.trim()
                .split(Regex("[\\s+]+"))
                .filter { it.isNotBlank() }
        }

        private fun encodeTagsPlusJoined(query: String): String {
            return normalizeTags(query).joinToString("+") {
                URLEncoder.encode(it, StandardCharsets.UTF_8)
            }
        }

        private fun isUnsafePahealTag(tag: String): Boolean {
            if (tag == "." || tag == ".." || tag.contains("..")) {
                return true
            }
            val decoded = try {
                URLDecoder.decode(tag, StandardCharsets.UTF_8)
            } catch (_: IllegalArgumentException) {
                return false
            }
            return decoded == "." || decoded == ".." || decoded.contains("..")
        }

        @JvmStatic
        fun buildXXUrl(query: String, apiKey: String? = xxApiKey, userId: String? = xxUserId): String {
            val tags = encodeTagsPlusJoined(query)
            val base = "https://api.rule34.xxx/index.php?page=dapi&s=post&q=index&limit=200&tags=$tags"
            return if (!apiKey.isNullOrBlank() && !userId.isNullOrBlank()) {
                val encodedKey = URLEncoder.encode(apiKey, StandardCharsets.UTF_8)
                val encodedUserId = URLEncoder.encode(userId, StandardCharsets.UTF_8)
                "$base&api_key=$encodedKey&user_id=$encodedUserId"
            } else {
                base
            }
        }

        @JvmStatic
        fun buildBooruUrl(query: String): String {
            val tags = encodeTagsPlusJoined(query)
            return "https://yande.re/post.xml?limit=200&tags=$tags"
        }

        @JvmStatic
        fun buildPahealUrl(query: String): String? {
            val tags = normalizeTags(query)
            if (tags.isEmpty() || tags.size > PAHEAL_MAX_TAGS || tags.any { isUnsafePahealTag(it) }) {
                return null
            }
            val encoded = tags.joinToString("%20") {
                URLEncoder.encode(it, StandardCharsets.UTF_8).replace("+", "%20")
            }
            return "https://rule34.paheal.net/rss/images/$encoded/1"
        }

        @JvmStatic
        fun buildAutocompleteUrl(input: String): String {
            return URIBuilder("https://ac.rule34.xxx/autocomplete.php")
                .addParameter("q", input)
                .build()
                .toASCIIString()
        }
    }
}