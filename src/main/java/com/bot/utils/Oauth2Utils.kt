package com.bot.utils


import com.bot.commands.control.CommandControlEvent
import com.bot.db.OauthConfigDAO
import com.bot.db.models.OauthClientType
import com.bot.db.models.OauthConfig
import com.bot.exceptions.OauthRefreshException
import com.bot.metrics.MetricsManager
import com.bot.tasks.OauthCheckerTask
import com.bot.tasks.OauthPollResponse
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
                              val successful: Boolean,
                              val clientType: OauthClientType = OauthClientType.TV) {
    companion object {
        fun fromJsonObject(json: JSONObject, clientType: OauthClientType = OauthClientType.TV): OauthSetupResponse {
            return OauthSetupResponse(
                json.getString("user_code"),
                json.getString("device_code"),
                json.getLong("interval"),
                json.getLong("expires_in"),
                json.getString("verification_url"),
                true,
                clientType
            )
        }
    }
}

class Oauth2Utils {
    companion object {
        private val logger = Logger.getLogger(Oauth2Utils::class.java.name)
        val client = OkHttpClient()
        private val oauthConfigDAO = OauthConfigDAO.getInstance()
        val metricsManager = MetricsManager.instance

        fun selectClientTypeForLogin(
            existingConfigs: List<OauthConfig>,
            enabledTypes: List<OauthClientType>,
            random: Random = Random()
        ): OauthClientType {
            if (enabledTypes.isEmpty()) {
                return OauthClientType.TV
            }
            if (enabledTypes.size == 1) {
                return enabledTypes.first()
            }

            val byType = existingConfigs.associateBy { it.clientType }
            val missing = enabledTypes.filter { it !in byType }
            if (missing.size == 1) {
                return missing.first()
            }
            if (missing.isNotEmpty()) {
                return missing[random.nextInt(missing.size)]
            }

            val unhealthy = enabledTypes.filter { byType[it]?.healthy == false }
            if (unhealthy.size == 1) {
                return unhealthy.first()
            }
            if (unhealthy.isNotEmpty()) {
                return unhealthy[random.nextInt(unhealthy.size)]
            }

            return enabledTypes[random.nextInt(enabledTypes.size)]
        }

        fun initOauthFlow(commandEvent: CommandControlEvent): OauthSetupResponse {
            val voiceConfig = VinnyConfig.instance().voiceConfig
            val existingConfigs = oauthConfigDAO.getOauthConfigs(commandEvent.getAuthorId())
            val clientType = selectClientTypeForLogin(existingConfigs, voiceConfig.enabledOauthClientTypes())
            logger.info("Initializing ${clientType.name} OAuth flow for user ${commandEvent.getAuthorId()}")

            val response: OauthSetupResponse = fetchDeviceCode(clientType)
            if (response.successful) {
                // Lets get a poller going to check for the flow completion
                val intervalMs = if (response.interval <= 0L) 10000L else response.interval * 1000L
                OauthCheckerTask(response.deviceCode, intervalMs, commandEvent, clientType).start()
            }
            return response
        }

        private fun fetchDeviceCode(clientType: OauthClientType): OauthSetupResponse {
            val oauthProperties = VinnyConfig.instance().voiceConfig.getOauthProperties(clientType)
            if (oauthProperties == null) {
                logger.error("OAuth properties missing for client type ${clientType.name}")
                return OauthSetupResponse("", "", 0, 0, "", false, clientType)
            }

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
                        logger.warn("OAuth device code request failed for ${clientType.name} with status code $statusCode")
                        return OauthSetupResponse("", "", 0, 0, "", false, clientType)
                    }

                    val responseBody = response.body!!.string()
                    val responseJson = JSONObject(responseBody)
                    return OauthSetupResponse.fromJsonObject(responseJson, clientType)
                }
            } catch (e: Exception) {
                logger.error("OAuth device code request failed for ${clientType.name}: ${e.message}", e)
                return OauthSetupResponse("", "", 0, 0, "", false, clientType)
            }
        }

        // Refreshes token and updates state in db
        fun refreshAccessToken(oauthConfig: OauthConfig): OauthConfig {
            val oauthProperties = VinnyConfig.instance().voiceConfig.getOauthProperties(oauthConfig.clientType)
                ?: throw OauthRefreshException("OAuth client ${oauthConfig.clientType.name} is not configured.")

            logger.info("Refreshing ${oauthConfig.clientType.name} OAuth access token for user ${oauthConfig.userId}")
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
                        logger.warn("OAuth token refresh failed for ${oauthConfig.clientType.name} with status code $statusCode")
                        throw OauthRefreshException("Failed to refresh oauth token. You may need to login again, try `~login` again to fix. Status code: $statusCode")
                    }

                    val responseBody = res.body!!.string()
                    val responseJson = JSONObject(responseBody)
                    val parsed = OauthPollResponse.fromJson(responseJson)
                    val toReturn = OauthConfig(
                        oauthConfig.userId,
                        oauthConfig.refreshToken,
                        parsed.accessToken,
                        parsed.tokenType,
                        parsed.tokenExpires,
                        true,
                        oauthConfig.clientType
                    )
                    oauthConfigDAO.setOauthConfig(toReturn)
                    return toReturn
                }
            } catch (e: Exception) {
                logger.error("OAuth token refresh error for ${oauthConfig.clientType.name}: ${e.message}", e)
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