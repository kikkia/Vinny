package com.bot.caching

import com.bot.utils.Logger
import com.bot.utils.VinnyConfig
import redis.clients.jedis.JedisPooled
import java.util.concurrent.ExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.atomic.AtomicInteger

class RedisCache private constructor(
    private var redis: JedisPooled?,
    private var enabled: Boolean,
    private var executor: ExecutorService?,
    private val logger: Logger?
) {

    internal constructor(
        redis: JedisPooled?,
        enabled: Boolean,
        executor: ExecutorService?
    ) : this(redis, enabled, executor, null)

    private constructor() : this(null, false, null, Logger(RedisCache::class.java.name)) {
        val config = VinnyConfig.instance()
        val cachingConfig = config.cachingConfig
        if (cachingConfig != null && cachingConfig.enabled) {
            try {
                val uri = buildRedisUri(
                    cachingConfig.redisUser,
                    cachingConfig.redisPassword,
                    cachingConfig.redisUrl,
                    cachingConfig.redisPort
                )
                redis = JedisPooled(uri)
                val counter = AtomicInteger(1)
                executor = ScheduledThreadPoolExecutor(2) { runnable ->
                    Thread(runnable, "redis-cache-worker-${counter.getAndIncrement()}").apply {
                        isDaemon = true
                    }
                }
                enabled = true
                logger?.info("Connected to redis")
            } catch (e: Exception) {
                logger?.warning("Failed to initialize redis cache, falling back to disabled", e)
                redis = null
                executor = null
                enabled = false
            }
        }
    }

    fun putStrList(key: String, value: List<String>, ttl: Long) {
        val client = redis
        val exec = executor
        if (!enabled || client == null || exec == null || value.isEmpty()) {
            return
        }
        exec.submit {
            try {
                client.del(key)
                client.rpush(key, *value.toTypedArray())
                client.expire(key, ttl)
            } catch (e: Exception) {
                logger?.warning("Failed to store entry in cache", e)
            }
        }
    }

    fun getStrList(key: String): List<String> {
        val client = redis
        if (!enabled || client == null) {
            return emptyList()
        }
        return try {
            client.lrange(key, 0, -1) ?: emptyList()
        } catch (e: Exception) {
            logger?.warning("Failed to read list entry from redis cache", e)
            emptyList()
        }
    }

    fun putString(key: String, value: String, ttl: Long) {
        val client = redis
        val exec = executor
        if (!enabled || client == null || exec == null) {
            return
        }
        exec.submit {
            try {
                client.setex(key, ttl, value)
            } catch (e: Exception) {
                logger?.warning("Failed to store entry in cache", e)
            }
        }
    }

    fun getStr(key: String): String? {
        val client = redis
        if (!enabled || client == null) {
            return null
        }
        return try {
            client.get(key)
        } catch (e: Exception) {
            logger?.warning("Failed to read string entry from redis cache", e)
            null
        }
    }

    companion object {
        @Volatile
        private var instance: RedisCache? = null

        fun getInstance(): RedisCache {
            return instance ?: synchronized(this) {
                instance ?: RedisCache().also { instance = it }
            }
        }

        @JvmStatic
        fun buildRedisUri(user: String?, password: String?, host: String?, port: String?): String {
            val auth = if (!password.isNullOrBlank()) {
                if (!user.isNullOrBlank()) "$user:$password@" else ":$password@"
            } else {
                ""
            }
            val safeHost = host?.trim().orEmpty()
            val safePort = port?.takeIf { it.isNotBlank() } ?: "6379"
            return "redis://$auth$safeHost:$safePort"
        }
    }
}
