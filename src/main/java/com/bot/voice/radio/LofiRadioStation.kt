package com.bot.voice.radio

import com.bot.utils.Logger
import kotlinx.coroutines.*
import org.json.JSONArray
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime

class LofiRadioStation(
    val name: String,
    val id: String,
    private val playlistUrl: String,
    private val httpClient: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
    private val refreshBuffer: Int = 1,
    private val autoStart: Boolean = true,
    private val initialBackoffMs: Long = 5_000L,
    private val maxBackoffMs: Long = 60_000L,
    private val clock: () -> Instant = { Instant.now() },
    private val logger: Logger? = Logger(LofiRadioStation::class.simpleName)
) {
    @Volatile
    private var playlist: List<PlaylistItem> = emptyList()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var nextTrackJob: Job? = null

    init {
        if (autoStart) {
            startRefreshLoop()
        }
    }

    fun getNowPlaying(): PlaylistItem? {
        val remaining = pruneExpired(playlist)
        if (remaining.isEmpty()) {
            logger?.warning("Empty playlist for station $id")
            return refreshPlaylistOnce(emptyList()).firstOrNull()
        }
        playlist = remaining
        return remaining.firstOrNull()
    }

    private fun startRefreshLoop() {
        nextTrackJob?.cancel()
        nextTrackJob = scope.launch {
            runRefreshLoop()
        }
    }

    private suspend fun runRefreshLoop() {
        var backoffMs = initialBackoffMs
        while (scope.isActive) {
            val now = clock()
            var remaining = pruneExpired(playlist, now)
            if (remaining.size <= refreshBuffer) {
                remaining = refreshPlaylistOnce(remaining)
            } else {
                playlist = remaining
            }

            val current = remaining.firstOrNull()
            if (current != null) {
                backoffMs = initialBackoffMs
                val delayMs = Duration.between(clock(), current.endTime.toInstant()).toMillis().coerceAtLeast(1L)
                delay(delayMs)
                val afterDelay = playlist
                playlist = if (afterDelay.isNotEmpty() && afterDelay.first() == current) {
                    pruneExpired(afterDelay.drop(1))
                } else {
                    pruneExpired(afterDelay)
                }
            } else {
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(maxBackoffMs)
            }
        }
    }

    private fun pruneExpired(items: List<PlaylistItem>, now: Instant = clock()): List<PlaylistItem> {
        return items.filter { it.endTime.toInstant().isAfter(now) }
    }

    private fun refreshPlaylistOnce(existingRemaining: List<PlaylistItem>): List<PlaylistItem> {
        val fetchedUnexpired = pruneExpired(fetchPlaylist())
        val updated = if (fetchedUnexpired.isNotEmpty()) fetchedUnexpired else existingRemaining
        playlist = updated
        return updated
    }

    private fun fetchPlaylist(): List<PlaylistItem> {
        return try {
            val request = HttpRequest.newBuilder()
                .uri(URI.create(playlistUrl.replace("{id}", id)))
                .timeout(Duration.ofSeconds(5))
                .build()
            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() == 200) {
                parsePlaylistJson(response.body())
            } else {
                logger?.warning("Error fetching playlist for station ${name}: ${response.statusCode()}")
                emptyList()
            }
        } catch (e: Exception) {
            logger?.warning("Exception fetching playlist for station ${name}: ${e.message}", e)
            emptyList()
        }
    }

    private fun parsePlaylistJson(jsonString: String): List<PlaylistItem> {
        val playlistItems = mutableListOf<PlaylistItem>()
        try {
            val jsonArray = JSONArray(jsonString)
            for (i in 0 until jsonArray.length()) {
                val jsonObject = jsonArray.getJSONObject(i)
                val slug = "${jsonObject.getInt("id")}-${jsonObject.getInt("fileId")}"
                playlistItems.add(
                    PlaylistItem(
                        id = jsonObject.getInt("id").toString(),
                        slug = slug,
                        artists = jsonObject.getString("artists"),
                        title = jsonObject.getString("title"),
                        image = jsonObject.optString("image", null),
                        duration = jsonObject.getDouble("duration"),
                        startTime = OffsetDateTime.parse(jsonObject.getString("startTime")),
                        endTime = OffsetDateTime.parse(jsonObject.getString("endTime"))
                    )
                )
            }
        } catch (e: Exception) {
            logger?.severe("Error parsing playlist JSON for station ${name}: ${e.message}", e)
        }
        return playlistItems
    }

    fun stop() {
        nextTrackJob?.cancel()
        scope.cancel()
    }
}
