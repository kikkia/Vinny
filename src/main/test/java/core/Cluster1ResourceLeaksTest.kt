package core

import club.minnced.discord.webhook.WebhookClient
import com.bot.caching.Cache
import com.bot.caching.CacheObject
import com.bot.caching.WebhookClientCache
import com.bot.db.GuildDAO
import com.bot.metrics.MetricsManager
import com.bot.preferences.GuildPreferencesManager
import com.bot.utils.Logger
import com.bot.utils.ScheduledCommandUtils
import net.dv8tion.jda.api.entities.Guild
import okhttp3.Response
import okhttp3.ResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.lang.reflect.Field
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class Cluster1ResourceLeaksTest {

    @Test
    fun testBuildLLStatsUrlNormalizesSchemesAndTrailingSlash() {
        assertEquals("http://localhost:2333/v4/stats", MetricsManager.buildLLStatsUrl("ws://localhost:2333"))
        assertEquals("http://localhost:2333/v4/stats", MetricsManager.buildLLStatsUrl("WS://localhost:2333/"))
        assertEquals("https://node.example.com/v4/stats", MetricsManager.buildLLStatsUrl("wss://node.example.com"))
        assertEquals("https://node.example.com/v4/stats", MetricsManager.buildLLStatsUrl("WSS://node.example.com///"))
        assertEquals("http://localhost:2333/v4/stats", MetricsManager.buildLLStatsUrl("http://localhost:2333/"))
        assertEquals("https://node.example.com/v4/stats", MetricsManager.buildLLStatsUrl("https://node.example.com"))
        assertEquals("http://localhost:2333/v4/stats", MetricsManager.buildLLStatsUrl("localhost:2333"))
        assertEquals("http://localhost:2333/v4/stats", MetricsManager.buildLLStatsUrl("localhost:2333/"))
    }

    @Test
    fun testHandleLLStatsResponseAlwaysClosesOnSuccessInvalidJsonAndError() {
        // 200 valid JSON
        val okResponse = mock(Response::class.java)
        val okBody = mock(ResponseBody::class.java)
        `when`(okResponse.isSuccessful).thenReturn(true)
        `when`(okResponse.code).thenReturn(200)
        `when`(okResponse.body).thenReturn(okBody)
        `when`(okBody.string()).thenReturn("""{"playingPlayers":3,"players":5}""")

        var recordedActive: Long? = null
        var recordedIdle: Long? = null
        val okWarnings = mutableListOf<String>()
        MetricsManager.handleLLStatsResponse(
            okResponse,
            "node-1",
            { active, idle ->
                recordedActive = active
                recordedIdle = idle
            },
            { msg -> okWarnings.add(msg) }
        )

        assertEquals(3L, recordedActive)
        assertEquals(2L, recordedIdle)
        assertTrue(okWarnings.isEmpty())
        verify(okResponse).close()

        // 200 invalid JSON
        val badJsonResponse = mock(Response::class.java)
        val badJsonBody = mock(ResponseBody::class.java)
        `when`(badJsonResponse.isSuccessful).thenReturn(true)
        `when`(badJsonResponse.code).thenReturn(200)
        `when`(badJsonResponse.body).thenReturn(badJsonBody)
        `when`(badJsonBody.string()).thenReturn("not valid json")

        var badJsonMetricsCalled = false
        val badJsonWarnings = mutableListOf<String>()
        MetricsManager.handleLLStatsResponse(
            badJsonResponse,
            "node-1",
            { _, _ -> badJsonMetricsCalled = true },
            { msg -> badJsonWarnings.add(msg) }
        )

        assertFalse(badJsonMetricsCalled)
        assertEquals(1, badJsonWarnings.size)
        verify(badJsonResponse).close()

        // 500 error
        val errorResponse = mock(Response::class.java)
        `when`(errorResponse.isSuccessful).thenReturn(false)
        `when`(errorResponse.code).thenReturn(500)

        var errorMetricsCalled = false
        val errorWarnings = mutableListOf<String>()
        MetricsManager.handleLLStatsResponse(
            errorResponse,
            "node-1",
            { _, _ -> errorMetricsCalled = true },
            { msg -> errorWarnings.add(msg) }
        )

        assertFalse(errorMetricsCalled)
        assertEquals(1, errorWarnings.size)
        assertTrue(errorWarnings[0].contains("500"))
        verify(errorResponse).close()
    }

    @Test
    fun testWebhookClientCacheDefaultConstantsAreInSeconds() {
        val metricsField: Field = MetricsManager::class.java.getDeclaredField("instance")
        metricsField.isAccessible = true
        val previousMetrics = metricsField.get(null)

        val cacheInstanceField: Field = WebhookClientCache::class.java.getDeclaredField("instance")
        cacheInstanceField.isAccessible = true
        val previousCache = cacheInstanceField.get(null)

        var defaultCache: WebhookClientCache? = null
        try {
            mockConstruction(Logger::class.java).use {
                metricsField.set(null, mock(MetricsManager::class.java))
                cacheInstanceField.set(null, null)

                defaultCache = WebhookClientCache.getInstance()

                assertTrue(defaultCache!!.cacheCheckIntervalSeconds in 1..3600)
                assertTrue(defaultCache!!.cacheObjectLifetimeSeconds in 1..86400)
                assertTrue(defaultCache!!.maxTotalLifetimeSeconds in 1..86400)
            }
        } finally {
            defaultCache?.let { shutdownCacheScheduler(it) }
            cacheInstanceField.set(null, previousCache)
            metricsField.set(null, previousMetrics)
        }
    }

    @Test
    fun testWebhookClientCacheClosesOnOverwriteRemoveAndRemoveAll() {
        var webhookCache: WebhookClientCache? = null
        try {
            mockConstruction(Logger::class.java).use {
                webhookCache = WebhookClientCache(10, 3600, 300, 7200, null)

                val client1 = mock(WebhookClient::class.java)
                val client2 = mock(WebhookClient::class.java)
                val client3 = mock(WebhookClient::class.java)
                val client4 = mock(WebhookClient::class.java)

                // put() overwrite closes previous client and keeps new one
                webhookCache!!.put("k1", client1)
                webhookCache!!.put("k1", client2)
                verify(client1).close()
                verify(client2, never()).close()
                assertSame(client2, webhookCache!!.get("k1"))

                // remove() closes evicted client
                webhookCache!!.remove("k1")
                verify(client2).close()
                assertNull(webhookCache!!.get("k1"))

                // removeAll() closes all remaining clients
                webhookCache!!.put("k3", client3)
                webhookCache!!.put("k4", client4)
                webhookCache!!.removeAll()
                verify(client3).close()
                verify(client4).close()
                assertEquals(0, webhookCache!!.size)
            }
        } finally {
            webhookCache?.let { shutdownCacheScheduler(it) }
        }
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun testWebhookClientCacheCleanupSurvivesThrowingCloseAndEvictsOtherExpiredClients() {
        var webhookCache: WebhookClientCache? = null
        try {
            mockConstruction(Logger::class.java).use {
                webhookCache = WebhookClientCache(10, 1, 300, 7200, null)

                val throwingClient = mock(WebhookClient::class.java)
                doThrow(RuntimeException("close failure")).`when`(throwingClient).close()
                val goodClient = mock(WebhookClient::class.java)

                webhookCache!!.put("bad", throwingClient)
                webhookCache!!.put("good", goodClient)

                val innerCache = getInnerCache(webhookCache!!)
                val mapField: Field = Cache::class.java.getDeclaredField("cacheMap")
                mapField.setAccessible(true)
                val cacheMap = mapField.get(innerCache) as ConcurrentHashMap<String, CacheObject<WebhookClient>>

                val expiredTimestamp = System.currentTimeMillis() - 10_000L
                cacheMap["bad"]!!.lastAccessed = expiredTimestamp
                cacheMap["good"]!!.lastAccessed = expiredTimestamp

                innerCache.cleanup()

                verify(throwingClient).close()
                verify(goodClient).close()
                assertEquals(0, webhookCache!!.size)
            }
        } finally {
            webhookCache?.let { shutdownCacheScheduler(it) }
        }
    }

    @Test
    fun testScheduledCommandUtilsSharedSchedulerSurvivesClientClose() {
        val url = "https://discord.com/api/webhooks/123456789012345678/dummyToken"
        val clientA = ScheduledCommandUtils.buildSharedWebhookClient(url)
        val clientB = ScheduledCommandUtils.buildSharedWebhookClient(url)

        clientA.close()

        val scheduler = ScheduledCommandUtils.getSharedWebhookScheduler()
        assertFalse(scheduler.isShutdown)

        val latch = CountDownLatch(1)
        scheduler.execute { latch.countDown() }
        assertTrue("Shared webhook scheduler did not execute task after client close", latch.await(5, TimeUnit.SECONDS))

        clientB.close()
        assertFalse(scheduler.isShutdown)
    }

    @Test
    fun testGuildPreferencesManagerDeduplicatesAsyncAddFreshGuild() {
        val guildDAO = mock(GuildDAO::class.java)
        val guild = mock(Guild::class.java)
        `when`(guild.id).thenReturn("guild-123")
        `when`(guildDAO.getGuildById("guild-123", true)).thenReturn(null)

        val releaseLatch = CountDownLatch(1)
        val firstDoneLatch = CountDownLatch(1)
        val submitted = AtomicInteger(0)
        val worker = Executors.newSingleThreadExecutor()

        val gatedExecutor = Executor { runnable ->
            val callIndex = submitted.incrementAndGet()
            worker.execute {
                if (callIndex == 1) {
                    releaseLatch.await(5, TimeUnit.SECONDS)
                }
                runnable.run()
                if (callIndex == 1) {
                    firstDoneLatch.countDown()
                }
            }
        }

        try {
            mockConstruction(Logger::class.java).use {
                val manager = GuildPreferencesManager(guildDAO, gatedExecutor)

                // First call returns null immediately without calling addFreshGuild on caller thread
                assertNull(manager.getSettings(guild))
                assertEquals(1, submitted.get())
                verify(guildDAO, never()).addFreshGuild(guild)

                // 4 more misses while the first async task is still pending must not submit again
                repeat(4) {
                    assertNull(manager.getSettings(guild))
                }
                assertEquals(1, submitted.get())
                verify(guildDAO, never()).addFreshGuild(guild)

                // Let the first async task finish
                releaseLatch.countDown()
                assertTrue("Timed out waiting for async addFreshGuild", firstDoneLatch.await(5, TimeUnit.SECONDS))
                verify(guildDAO, times(1)).addFreshGuild(guild)

                // After completion, a new miss schedules again
                assertNull(manager.getSettings(guild))
                assertEquals(2, submitted.get())
                worker.submit {}.get(5, TimeUnit.SECONDS)
                verify(guildDAO, times(2)).addFreshGuild(guild)
            }
        } finally {
            worker.shutdownNow()
        }
    }

    private fun getInnerCache(webhookCache: WebhookClientCache): Cache<*> {
        val cacheField: Field = WebhookClientCache::class.java.getDeclaredField("cache")
        cacheField.setAccessible(true)
        return cacheField.get(webhookCache) as Cache<*>
    }

    private fun shutdownCacheScheduler(webhookCache: WebhookClientCache) {
        val innerCache = getInnerCache(webhookCache)
        val executorField: Field = Cache::class.java.getDeclaredField("executorService")
        executorField.setAccessible(true)
        val executor = executorField.get(innerCache) as? ScheduledExecutorService
        executor?.shutdownNow()
    }
}
