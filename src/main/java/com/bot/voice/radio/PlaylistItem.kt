package com.bot.voice.radio

import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime

data class PlaylistItem(
    val id: String,
    val slug: String,
    val artists: String,
    val title: String,
    val image: String?,
    val duration: Double,
    val startTime: OffsetDateTime,
    val endTime: OffsetDateTime
) {
    fun getCurrentTime(): Long {
        return Duration.between(startTime.toInstant(), Instant.now()).toMillis().coerceAtLeast(0L)
    }
}
