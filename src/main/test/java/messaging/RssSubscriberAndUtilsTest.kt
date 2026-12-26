package messaging

import com.bot.db.RssDAO
import com.bot.messaging.RssSubscriber
import com.bot.metrics.MetricsManager
import com.bot.models.RssProvider
import com.bot.models.RssSubscription
import com.bot.utils.RssUtils
import io.nats.client.Connection
import io.nats.client.Dispatcher
import io.nats.client.Message
import io.nats.client.MessageHandler
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.entities.SelfUser
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.nio.charset.StandardCharsets
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class RssSubscriberAndUtilsTest {

    @Before
    fun setUp() {
        RssUtils.clearNsfwCache()
    }

    @After
    fun tearDown() {
        RssUtils.clearNsfwCache()
    }

    private fun mockMessage(payload: String): Message {
        val msg = mock(Message::class.java)
        `when`(msg.data).thenReturn(payload.toByteArray(StandardCharsets.UTF_8))
        return msg
    }

    private fun rssJson(channel: String, url: String = "https://example.com/post"): String {
        return JSONObject()
            .put("channel", channel)
            .put("url", url)
            .put("provider", RssProvider.REDDIT.value)
            .put("subject", "testsub")
            .put("displayName", "r/testsub")
            .toString()
    }

    @Test
    fun testPoisonPillNonBlockingDeliveryAndIdempotentClose() {
        val connection = mock(Connection::class.java)
        val dispatcher = mock(Dispatcher::class.java)
        val metrics = mock(MetricsManager::class.java)
        val jda = mock(JDA::class.java)

        var capturedHandler: MessageHandler? = null
        `when`(connection.createDispatcher(any(MessageHandler::class.java))).thenAnswer { invocation ->
            capturedHandler = invocation.getArgument(0)
            dispatcher
        }

        val workerPool = ThreadPoolExecutor(
            2,
            2,
            60L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(10)
        )

        val slowStarted = CountDownLatch(1)
        val releaseSlow = CountDownLatch(1)
        val slowDone = CountDownLatch(1)
        val fastDone = CountDownLatch(1)
        val delivered = CopyOnWriteArrayList<String>()

        val subscriber = RssSubscriber(
            natsConnection = connection,
            subject = "rss.test",
            shardingManager = null,
            metricsManager = metrics,
            workerPool = workerPool,
            shardLookup = { jda },
            deliveryHandler = { update, _ ->
                when (update.channel) {
                    "slow-channel" -> {
                        slowStarted.countDown()
                        releaseSlow.await(5, TimeUnit.SECONDS)
                        delivered.add(update.channel)
                        slowDone.countDown()
                    }
                    "fast-channel" -> {
                        delivered.add(update.channel)
                        fastDone.countDown()
                    }
                }
            },
            logger = null
        )

        try {
            verify(dispatcher).subscribe("rss.test")
            val handler = capturedHandler
            assertNotNull("Dispatcher MessageHandler should be captured", handler)

            // 1. Malformed non-JSON poison pill must not throw and must record malformed metric.
            handler!!.onMessage(mockMessage("not-json{{{"))
            verify(metrics, times(1)).markRssEventMalformed()

            // 2. Slow message blocks worker thread 1.
            handler.onMessage(mockMessage(rssJson("slow-channel")))
            assertTrue("Slow delivery should have started", slowStarted.await(5, TimeUnit.SECONDS))

            // 3. Fast message must complete while slow message is still blocked.
            handler.onMessage(mockMessage(rssJson("fast-channel")))
            assertTrue("Fast delivery should finish while slow is blocked", fastDone.await(5, TimeUnit.SECONDS))
            assertTrue(delivered.contains("fast-channel"))
            assertFalse("Slow delivery should still be blocked", delivered.contains("slow-channel"))

            // 4. Release slow message and verify both delivered.
            releaseSlow.countDown()
            assertTrue("Slow delivery should finish after latch release", slowDone.await(5, TimeUnit.SECONDS))
            assertTrue(delivered.contains("slow-channel"))
            assertEquals(2, delivered.size)
            verify(metrics, times(2)).markRssEventReceived(RssProvider.REDDIT)

            // 5. Idempotent close().
            subscriber.close()
            subscriber.close()
            verify(connection, times(1)).closeDispatcher(dispatcher)
            verify(connection, times(1)).drain(Duration.ofSeconds(5))
            assertTrue("Worker pool should be shut down after close()", workerPool.isShutdown)
        } finally {
            releaseSlow.countDown()
            if (!workerPool.isShutdown) {
                workerPool.shutdownNow()
            }
        }
    }

    @Test
    fun testRejectedExecutionMarksEventDropped() {
        val connection = mock(Connection::class.java)
        val dispatcher = mock(Dispatcher::class.java)
        val metrics = mock(MetricsManager::class.java)
        val rejectingPool = mock(ExecutorService::class.java)

        `when`(connection.createDispatcher(any(MessageHandler::class.java))).thenReturn(dispatcher)
        doThrow(RejectedExecutionException("full")).`when`(rejectingPool).execute(any(Runnable::class.java))

        val subscriber = RssSubscriber(
            natsConnection = connection,
            subject = "rss.test",
            shardingManager = null,
            metricsManager = metrics,
            workerPool = rejectingPool,
            shardLookup = { mock(JDA::class.java) },
            deliveryHandler = { _, _ -> },
            logger = null
        )

        try {
            subscriber.handleRawMessage(rssJson("ch-1").toByteArray(StandardCharsets.UTF_8))
            verify(metrics, times(1)).markRssEventDropped()
        } finally {
            subscriber.close()
        }
    }

    @Test
    fun testIsSubscriptionNsfwNullCachingExpiryInvalidationAndErrors() {
        val dao = mock(RssDAO::class.java)
        val now = AtomicLong(1_000_000L)
        val provider = RssProvider.REDDIT.value
        val subject = "testsub"

        // Null row returns false without NPE and is NOT cached.
        `when`(dao.getBySubjectAndProvider(subject, provider)).thenReturn(null)
        assertFalse(RssUtils.isSubscriptionNsfw(subject, provider, dao, now::get))
        assertFalse(RssUtils.isSubscriptionNsfw(subject, provider, dao, now::get))
        verify(dao, times(2)).getBySubjectAndProvider(subject, provider)

        // Non-null row IS cached within TTL.
        val nsfwSub = RssSubscription(1, subject, RssProvider.REDDIT, true, "r/testsub")
        `when`(dao.getBySubjectAndProvider(subject, provider)).thenReturn(nsfwSub)
        assertTrue(RssUtils.isSubscriptionNsfw(subject, provider, dao, now::get))
        now.addAndGet(60_000L)
        assertTrue(RssUtils.isSubscriptionNsfw(subject, provider, dao, now::get))
        verify(dao, times(3)).getBySubjectAndProvider(subject, provider)

        // Invalidate forces immediate refresh.
        val sfwSub = RssSubscription(1, subject, RssProvider.REDDIT, false, "r/testsub")
        `when`(dao.getBySubjectAndProvider(subject, provider)).thenReturn(sfwSub)
        RssUtils.invalidateNsfwCache(subject, provider)
        assertFalse(RssUtils.isSubscriptionNsfw(subject, provider, dao, now::get))
        verify(dao, times(4)).getBySubjectAndProvider(subject, provider)

        // Expiry refreshes after 5 minutes TTL.
        `when`(dao.getBySubjectAndProvider(subject, provider)).thenReturn(nsfwSub)
        now.addAndGet(5 * 60 * 1000L)
        assertTrue(RssUtils.isSubscriptionNsfw(subject, provider, dao, now::get))
        verify(dao, times(5)).getBySubjectAndProvider(subject, provider)

        // SQLException returns false, calls error callback, and is NOT cached.
        val errSubject = "errorsub"
        var errorCalled = 0
        `when`(dao.getBySubjectAndProvider(errSubject, provider)).thenThrow(SQLException("boom"))
        assertFalse(
            RssUtils.isSubscriptionNsfw(
                cleanedSubject = errSubject,
                provider = provider,
                rssDAO = dao,
                clock = now::get,
                onError = { _, _ -> errorCalled++ }
            )
        )
        assertFalse(
            RssUtils.isSubscriptionNsfw(
                cleanedSubject = errSubject,
                provider = provider,
                rssDAO = dao,
                clock = now::get,
                onError = { _, _ -> errorCalled++ }
            )
        )
        assertEquals(2, errorCalled)
        verify(dao, times(2)).getBySubjectAndProvider(errSubject, provider)
    }

    @Test
    fun testBuildMessageDisablesAllAllowedMentions() {
        val jda = mock(JDA::class.java)
        val selfUser = mock(SelfUser::class.java)
        `when`(jda.selfUser).thenReturn(selfUser)
        `when`(selfUser.avatarUrl).thenReturn("https://example.com/avatar.png")

        val message = RssUtils.buildMessage("Hello @everyone <@123> <@&456>", jda)
        val buffer = Buffer()
        message.body.writeTo(buffer)
        val json = JSONObject(buffer.readUtf8())

        assertTrue("Payload should include allowed_mentions", json.has("allowed_mentions"))
        val allowedMentions = json.getJSONObject("allowed_mentions")
        assertTrue("allowed_mentions should include parse array", allowedMentions.has("parse"))
        assertEquals("No mention types should be parsed", 0, allowedMentions.getJSONArray("parse").length())
        if (allowedMentions.has("users")) {
            assertEquals(0, allowedMentions.getJSONArray("users").length())
        }
        if (allowedMentions.has("roles")) {
            assertEquals(0, allowedMentions.getJSONArray("roles").length())
        }
    }
}
