package core

import com.bot.caching.RedisCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.any
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import redis.clients.jedis.JedisPooled
import redis.clients.jedis.exceptions.JedisConnectionException
import java.util.concurrent.ExecutorService

class RedisCacheTest {

    @Test
    fun testGetStrListAndGetStrFallbackGracefullyOnJedisException() {
        val jedis = mock(JedisPooled::class.java)
        `when`(jedis.lrange("r34Cache:fox", 0, -1)).thenThrow(JedisConnectionException("Connection refused"))
        `when`(jedis.get("pixiv:session")).thenThrow(JedisConnectionException("Connection refused"))

        val cache = RedisCache(jedis, true, null)

        assertTrue(cache.getStrList("r34Cache:fox").isEmpty())
        assertNull(cache.getStr("pixiv:session"))
    }

    @Test
    fun testDisabledRedisCacheDoesNotTouchClient() {
        val cache = RedisCache(null, false, null)

        assertTrue(cache.getStrList("k").isEmpty())
        assertNull(cache.getStr("k"))
        cache.putStrList("k", listOf("v1"), 60L)
        cache.putString("k", "v", 60L)
    }

    @Test
    fun testPutStrListDeletesBeforeRpushAndSetsExpire() {
        val jedis = mock(JedisPooled::class.java)
        val executor = mock(ExecutorService::class.java)
        `when`(executor.submit(any(Runnable::class.java))).thenAnswer { invocation ->
            val runnable = invocation.getArgument<Runnable>(0)
            runnable.run()
            null
        }

        val cache = RedisCache(jedis, true, executor)
        cache.putStrList("r34Cache:fox", listOf("url1", "url2"), 120L)

        val order = inOrder(jedis)
        order.verify(jedis).del("r34Cache:fox")
        order.verify(jedis).rpush("r34Cache:fox", "url1", "url2")
        order.verify(jedis).expire("r34Cache:fox", 120L)
    }

    @Test
    fun testBuildRedisUriHandlesMissingCredentials() {
        assertEquals("redis://localhost:6379", RedisCache.buildRedisUri(null, null, "localhost", "6379"))
        assertEquals("redis://localhost:6379", RedisCache.buildRedisUri("", "", "localhost", "6379"))
        assertEquals("redis://:secret@localhost:6379", RedisCache.buildRedisUri(null, "secret", "localhost", "6379"))
        assertEquals("redis://default:secret@144.172.71.113:6379", RedisCache.buildRedisUri("default", "secret", "144.172.71.113", "6379"))
    }
}
