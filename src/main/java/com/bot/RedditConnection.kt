package com.bot

import com.bot.utils.VinnyConfig.Companion.instance
import net.dean.jraw.RedditClient
import net.dean.jraw.http.HttpRequest
import net.dean.jraw.http.HttpResponse
import net.dean.jraw.http.NetworkAdapter
import net.dean.jraw.http.OkHttpNetworkAdapter
import net.dean.jraw.http.UserAgent
import net.dean.jraw.oauth.Credentials
import net.dean.jraw.oauth.OAuthHelper.automatic
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.*
import java.util.concurrent.TimeUnit

/**
 * Class that handles the generation and managment of the connection to the Reddit API
 */
class RedditConnection private constructor() {
    @JvmField
    val client: RedditClient

    /**
     * Generates a new connection to reddit API.
     */
    init {
        val config = instance()
        val clientID = config.thirdPartyConfig!!.redditClientId
        val redditSecret = config.thirdPartyConfig.redditClientToken
        // Load Credentials
        val oauthCreds = Credentials.userless(clientID!!, redditSecret!!, UUID.randomUUID())

        // Create a unique InternalGuildMembership-Agent
        val userAgent = UserAgent("bot", "kikkia.vinny", "1.0.0", "Kikkia")

        val okHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()

        // Authenticate
        client = automatic(ClosingNetworkAdapter(OkHttpNetworkAdapter(userAgent, okHttpClient)), oauthCreds)
        client.logHttp = false
        client.retryLimit = 2
    }

    val isHealthy: Boolean
        /**
         * Determines if the current connection to the reddit API is healthy.
         * @return true if healty
         */
        get() =// TODO: Determine a way to judge health, probably just do a simple get request.
            true

    /**
     * Wraps a JRAW NetworkAdapter to eagerly read and close the underlying OkHttp Response,
     * preventing connection leaks on 5xx retries or non-JSON error responses in JRAW 1.2.0.
     */
    class ClosingNetworkAdapter(private val delegate: NetworkAdapter) : NetworkAdapter {
        override var userAgent: UserAgent
            get() = delegate.userAgent
            set(value) {
                delegate.userAgent = value
            }

        override fun execute(r: HttpRequest): HttpResponse {
            val res = delegate.execute(r)
            res.raw.use {
                // Force eager evaluation of HttpResponse.body (cached via Kotlin Lazy) while closing raw OkHttp Response
                res.body
            }
            return res
        }

        override fun connect(url: String, listener: WebSocketListener): WebSocket {
            return delegate.connect(url, listener)
        }
    }

    companion object {
        @Volatile
        private var instance: RedditConnection? = null
        private val tokenRenewLock = Any()
        @Volatile
        private var lastForcedRenewMs: Long = 0L

        internal const val PROACTIVE_RENEW_BUFFER_MS: Long = 60_000L
        internal const val FORCED_RENEW_COOLDOWN_MS: Long = 60_000L

        @JvmStatic
        @Synchronized
        fun getInstance(): RedditConnection {
            if (instance == null) instance = RedditConnection()
            return instance!!
        }

        /**
         * Tries to reconnect to the reddit client. Called if the current connection is unhealthy.
         * @return a new RedditClient
         */
        @Synchronized
        fun refreshConnection(): RedditConnection {
            instance = RedditConnection()
            return instance!!
        }

        @JvmStatic
        @JvmOverloads
        fun ensureFreshToken(
            client: RedditClient,
            bufferMs: Long = PROACTIVE_RENEW_BUFFER_MS,
            nowMs: Long = System.currentTimeMillis()
        ): Boolean {
            val authManager = client.authManager
            if (!authManager.canRenew()) {
                return false
            }
            if (needsProactiveRenew(authManager.current, authManager.needsRenewing(), bufferMs, nowMs)) {
                synchronized(tokenRenewLock) {
                    if (needsProactiveRenew(authManager.current, authManager.needsRenewing(), bufferMs, nowMs)) {
                        authManager.renew()
                        return true
                    }
                }
            }
            return false
        }

        private fun needsProactiveRenew(
            current: net.dean.jraw.models.OAuthData?,
            managerNeedsRenewing: Boolean,
            bufferMs: Long,
            nowMs: Long
        ): Boolean {
            return current == null || managerNeedsRenewing || (current.expiration.time - nowMs <= bufferMs)
        }

        @JvmStatic
        @JvmOverloads
        fun forceRenewIfCooldownElapsed(
            client: RedditClient,
            cooldownMs: Long = FORCED_RENEW_COOLDOWN_MS,
            nowMs: Long = System.currentTimeMillis()
        ): Boolean {
            synchronized(tokenRenewLock) {
                if (!client.authManager.canRenew() || (nowMs - lastForcedRenewMs) < cooldownMs) {
                    return false
                }
                client.authManager.renew()
                lastForcedRenewMs = nowMs
                return true
            }
        }

        @JvmStatic
        fun resetRenewCooldownForTests() {
            lastForcedRenewMs = 0L
        }
    }
}
