package com.bot.utils


import com.bot.commands.control.CommandControlEvent
import com.bot.db.OauthConfigDAO
import com.bot.db.models.OauthConfig
import com.bot.exceptions.OauthRefreshException
import com.bot.metrics.MetricsManager
import com.bot.tasks.OauthCheckerTask
import com.bot.tasks.OauthPollResponse
import com.jagrosh.jdautilities.command.CommandEvent
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import org.apache.log4j.Logger
import org.json.JSONObject
import java.util.*


data class OauthSetupResponse(val userCode: String,
                              val deviceCode: String,
                              val interval: Long,
                              val expiresIn: Long,
                              val verificationUrl: String,
                              val successful: Boolean) {
    companion object {
        fun fromJsonObject(json: JSONObject): OauthSetupResponse {
            return OauthSetupResponse(
                json.getString("user_code"),
                json.getString("device_code"),
                json.getLong("interval"),
                json.getLong("expires_in"),
                json.getString("verification_url"),
                true
            )
        }
    }
}

class Oauth2Utils {
    companion object {
        private val logger = Logger.getLogger(Oauth2Utils::class.java.name)
        val client = OkHttpClient()
        private val oauthProperties = VinnyConfig.instance().voiceConfig.oauthConfig
        private val oauthConfigDAO = OauthConfigDAO.getInstance()
        val metricsManager = MetricsManager.instance

         fun initOauthFlow(commandEvent: CommandControlEvent): OauthSetupResponse {
            val response: OauthSetupResponse = fetchDeviceCode()
            if (response.successful) {
                // Lets get a poller going to check for the flow completion
                val intervalMs = if (response.interval <= 0L) 10000L else response.interval * 1000L
                OauthCheckerTask(response.deviceCode, intervalMs, commandEvent).start()
            }
            return response
         }

        private fun fetchDeviceCode(): OauthSetupResponse {
            val jsonObject = JSONObject()
                    .put("client_id", oauthProperties.clientId)
                    .put("scope", oauthProperties.scopes)
                    .put("device_id", UUID.randomUUID().toString().replace("-", ""))
                    .put("device_model", oauthProperties.device)

            val requestBody = RequestBody.create("application/json".toMediaType(), jsonObject.toString().toByteArray())

            val request = Request.Builder()
                    .url(oauthProperties.codeAddress)
                    .post(requestBody)
                    .build()

            try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        val statusCode = response.code
                        logger.warn("OAuth device code request failed with status code $statusCode")
                        return OauthSetupResponse("", "", 0, 0, "", false)
                    }

                    val responseBody = response.body!!.string()
                    val responseJson = JSONObject(responseBody)
                    return OauthSetupResponse.fromJsonObject(responseJson)
                }
            } catch (e: Exception) {
                logger.error("OAuth device code request failed: ${e.message}", e)
                return OauthSetupResponse("", "", 0, 0, "", false)
            }
        }

        // Refreshes token and updates state in db
        fun refreshAccessToken(oauthConfig: OauthConfig): OauthConfig {
            logger.info("Refreshing OAuth access token for user ${oauthConfig.userId}")
            val jsonObject = JSONObject()
                    .put("client_id", oauthProperties.clientId)
                    .put("client_secret", oauthProperties.clientSecret)
                    .put("refresh_token", oauthConfig.refreshToken)
                    .put("grant_type", "refresh_token")
            val requestBody = RequestBody.create("application/json".toMediaType(), jsonObject.toString().toByteArray())
            val request = Request.Builder()
                    .url(oauthProperties.refreshAddress)
                    .post(requestBody)
                    .build()

            try {
                client.newCall(request).execute().use { res ->
                    if (!res.isSuccessful) {
                        val statusCode = res.code
                        logger.warn("OAuth token refresh failed with status code $statusCode")
                        throw OauthRefreshException("Failed to refresh oauth token. You may need to login again, try `~login` again to fix. Status code: $statusCode")
                    }

                    val responseBody = res.body!!.string()
                    val responseJson = JSONObject(responseBody)
                    val parsed = OauthPollResponse.fromJson(responseJson)
                    val toReturn = OauthConfig(oauthConfig.userId, oauthConfig.refreshToken, parsed.accessToken, parsed.tokenType, parsed.tokenExpires, true)
                    oauthConfigDAO.setOauthConfig(toReturn)
                    return toReturn
                }
            } catch (e: Exception) {
                logger.error("OAuth token refresh error: ${e.message}", e)
                // Save a failed oauth refresh
                oauthConfig.healthy = false
                oauthConfigDAO.setOauthConfig(oauthConfig)
                if (e is OauthRefreshException) {
                    throw e
                }
                throw OauthRefreshException("Unexpected Exception encountered during token refresh: ${e.message}")
            }
        }
    }
}