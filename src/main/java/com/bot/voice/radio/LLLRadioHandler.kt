package com.bot.voice.radio

import com.bot.voice.GuildVoiceConnection


import com.bot.metrics.MetricsManager
import dev.arbjerg.lavalink.client.AbstractAudioLoadResultHandler
import dev.arbjerg.lavalink.client.player.LoadFailed
import dev.arbjerg.lavalink.client.player.PlaylistLoaded
import dev.arbjerg.lavalink.client.player.SearchResult
import dev.arbjerg.lavalink.client.player.TrackLoaded
import org.apache.log4j.Logger

class LLLRadioHandler(
    private val guildVoiceConnection: GuildVoiceConnection,
    private val playlistItem: PlaylistItem,
    private val retryCount: Int = 0,
    private val metricsManager: MetricsManager? = MetricsManager.instance,
    private val randomStationProvider: () -> LofiRadioStation? = { LofiRadioService.randomStation() }
) : AbstractAudioLoadResultHandler() {

    companion object {
        const val MAX_RADIO_RETRIES = 3
    }

    val logger = Logger.getLogger(this::class.java.name)
    override fun ontrackLoaded(result: TrackLoaded) {
        try {
            val track = result.track
            val toQueue = RadioQueuedAudioTrack(track, "Radio", 0, playlistItem)
            guildVoiceConnection.queueRadioTrack(toQueue)
        } catch (e: Exception) {
            logger.error(e.message, e)
        }
    }

    override fun onPlaylistLoaded(result: PlaylistLoaded) {

    }

    override fun onSearchResultLoaded(result: SearchResult) {

    }

    override fun noMatches() {
        metricsManager?.markRadioError("NOT_FOUND")
        if (retryCount >= MAX_RADIO_RETRIES) {
            guildVoiceConnection.sendMessageToChannel("Failed to find a working radio station, stopping radio.")
            guildVoiceConnection.stopRadio()
            return
        }
        val nextStation = randomStationProvider()
        if (nextStation == null) {
            guildVoiceConnection.sendMessageToChannel("Radio stations are currently unavailable, stopping radio.")
            guildVoiceConnection.stopRadio()
            return
        }
        guildVoiceConnection.setRadio(nextStation, retryCount + 1)
    }

    override fun loadFailed(result: LoadFailed) {
        metricsManager?.markTrackLoadFailed(result.exception.message + ":" + result.exception.cause)
        guildVoiceConnection.sendMessageToChannel("Failed to load radio, sorry.")
        guildVoiceConnection.stopRadio()
    }
}