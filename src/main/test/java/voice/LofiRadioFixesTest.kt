package voice

import com.bot.metrics.MetricsManager
import com.bot.voice.GuildVoiceConnection
import com.bot.voice.radio.LLLRadioHandler
import com.bot.voice.radio.LofiRadioStation
import com.bot.voice.radio.PlaylistItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.any
import org.mockito.Mockito.anyInt
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicInteger

class LofiRadioFixesTest {

    private fun expiredPlaylistJson(): String {
        val start = OffsetDateTime.now().minusMinutes(5)
        val end = OffsetDateTime.now().minusMinutes(1)
        return """
            [
              {
                "id": 101,
                "fileId": 202,
                "artists": "Test Artist",
                "title": "Expired Song",
                "image": "https://example.com/img.png",
                "duration": 240.0,
                "startTime": "$start",
                "endTime": "$end"
              }
            ]
        """.trimIndent()
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun testExpiredPlaylistDoesNotStackOverflowAndBacksOffAndStops() {
        val httpClient = mock(HttpClient::class.java)
        val response = mock(HttpResponse::class.java) as HttpResponse<String>
        val fetchCount = AtomicInteger(0)

        `when`(response.statusCode()).thenReturn(200)
        `when`(response.body()).thenReturn(expiredPlaylistJson())
        `when`(
            httpClient.send(
                any(HttpRequest::class.java),
                (any(HttpResponse.BodyHandler::class.java) as? HttpResponse.BodyHandler<String>)
                    ?: HttpResponse.BodyHandlers.ofString()
            )
        ).thenAnswer {
            fetchCount.incrementAndGet()
            response
        }

        val station = LofiRadioStation(
            name = "Test Station",
            id = "1",
            playlistUrl = "https://example.com/station/{id}",
            httpClient = httpClient,
            refreshBuffer = 1,
            autoStart = true,
            initialBackoffMs = 20L,
            maxBackoffMs = 80L,
            logger = null
        )

        try {
            // Backoff is 20 -> 40 -> 80 -> 80 ms, so ~4 fetches in 200ms (well bounded, no tight loop / SOE)
            Thread.sleep(200L)
            val countBeforeStop = fetchCount.get()
            assertTrue("Expected at least 1 fetch, got $countBeforeStop", countBeforeStop >= 1)
            assertTrue("Expected bounded fetch count under backoff, got $countBeforeStop", countBeforeStop <= 8)

            station.stop()
            Thread.sleep(60L)
            val countAfterStop = fetchCount.get()
            Thread.sleep(150L)
            assertEquals("Expected no further fetches after stop()", countAfterStop, fetchCount.get())
        } finally {
            station.stop()
        }
    }

    @Test
    fun testPlaylistItemGetCurrentTimeNonNegativeWhenStartInFuture() {
        val futureItem = PlaylistItem(
            id = "1",
            slug = "1-1",
            artists = "Artist",
            title = "Future Track",
            image = null,
            duration = 180.0,
            startTime = OffsetDateTime.now().plusMinutes(5),
            endTime = OffsetDateTime.now().plusMinutes(8)
        )
        assertEquals(0L, futureItem.getCurrentTime())

        val startedItem = PlaylistItem(
            id = "2",
            slug = "2-1",
            artists = "Artist",
            title = "Started Track",
            image = null,
            duration = 180.0,
            startTime = OffsetDateTime.now().minusSeconds(3),
            endTime = OffsetDateTime.now().plusMinutes(3)
        )
        assertTrue("Expected elapsed ms >= 2000, got ${startedItem.getCurrentTime()}", startedItem.getCurrentTime() >= 2000L)
    }

    @Test
    fun testLLLRadioHandlerRetriesUpToMaxAndStops() {
        val item = PlaylistItem(
            id = "1",
            slug = "1-1",
            artists = "Artist",
            title = "Track",
            image = null,
            duration = 180.0,
            startTime = OffsetDateTime.now().minusSeconds(10),
            endTime = OffsetDateTime.now().plusMinutes(3)
        )

        // Retry path when retryCount < MAX_RADIO_RETRIES
        val connRetry = mock(GuildVoiceConnection::class.java)
        val metricsRetry = mock(MetricsManager::class.java)
        val nextStation = mock(LofiRadioStation::class.java)
        val retryHandler = LLLRadioHandler(
            guildVoiceConnection = connRetry,
            playlistItem = item,
            retryCount = 0,
            metricsManager = metricsRetry,
            randomStationProvider = { nextStation }
        )
        retryHandler.noMatches()
        verify(metricsRetry).markRadioError("NOT_FOUND")
        verify(connRetry).setRadio(nextStation, 1)
        verify(connRetry, never()).stopRadio()

        // Exhausted retries: stops radio and sends error message
        val connStop = mock(GuildVoiceConnection::class.java)
        val metricsStop = mock(MetricsManager::class.java)
        val exhaustedHandler = LLLRadioHandler(
            guildVoiceConnection = connStop,
            playlistItem = item,
            retryCount = LLLRadioHandler.MAX_RADIO_RETRIES,
            metricsManager = metricsStop,
            randomStationProvider = { nextStation }
        )
        exhaustedHandler.noMatches()
        verify(metricsStop).markRadioError("NOT_FOUND")
        verify(connStop).sendMessageToChannel("Failed to find a working radio station, stopping radio.")
        verify(connStop).stopRadio()
        verify(connStop, never()).setRadio(any(LofiRadioStation::class.java) ?: nextStation, anyInt())

        // Null station provider: stops radio cleanly
        val connNull = mock(GuildVoiceConnection::class.java)
        val metricsNull = mock(MetricsManager::class.java)
        val nullProviderHandler = LLLRadioHandler(
            guildVoiceConnection = connNull,
            playlistItem = item,
            retryCount = 0,
            metricsManager = metricsNull,
            randomStationProvider = { null }
        )
        nullProviderHandler.noMatches()
        verify(metricsNull).markRadioError("NOT_FOUND")
        verify(connNull).sendMessageToChannel("Radio stations are currently unavailable, stopping radio.")
        verify(connNull).stopRadio()
        verify(connNull, never()).setRadio(any(LofiRadioStation::class.java) ?: nextStation, anyInt())
    }
}
