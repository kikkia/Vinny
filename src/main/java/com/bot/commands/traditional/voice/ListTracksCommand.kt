package com.bot.commands.traditional.voice

import com.bot.commands.traditional.VoiceCommand
import com.bot.voice.BaseAudioTrack
import com.bot.voice.QueuedAudioTrack
import com.jagrosh.jdautilities.command.CommandEvent
import com.jagrosh.jdautilities.commons.waiter.EventWaiter
import com.jagrosh.jdautilities.menu.Paginator
import datadog.trace.api.Trace
import java.util.concurrent.TimeUnit

class ListTracksCommand(private val waiter: EventWaiter) : VoiceCommand() {

    @Trace(operationName = "executeCommand", resourceName = "ListTracks")
    override fun executeCommand(commandEvent: CommandEvent) {
        val voiceConnection = guildVoiceProvider.getGuildVoiceConnection(commandEvent.guild.idLong)
        if (voiceConnection == null || !voiceConnection.isConnected()) {
            commandEvent.reply(commandEvent.client.warning + " I am not currently playing audio.")
            return
        }
        val nowPlaying = voiceConnection.nowPlaying()
        val tracks: List<BaseAudioTrack> = voiceConnection.getQueuedTracks()
        val trackNames = ArrayList<String>()

        if (nowPlaying == null) {
            commandEvent.replyWarning("No tracks are being played")
            return
        }

        trackNames.add("Now Playing: ${nowPlaying.track.info.title}")

        tracks.forEach {
            trackNames.add("${trackNames.size}: ${it.track.info.title}")
        }
        Paginator.Builder()
            .setColumns(1)
            .setItemsPerPage(15)
            .useNumberedItems(false)
            .showPageNumbers(true)
            .setEventWaiter(waiter)
            .setUsers(commandEvent.author)
            .setTimeout(30, TimeUnit.SECONDS)
            .waitOnSinglePage(false)
            .setFinalAction { message -> message.clearReactions().queue({}, {}) }
            .setText("Tracks in the queue")
            .setColor(commandEvent.selfMember.color)
            .setItems(*trackNames.toTypedArray())
            .build()
            .paginate(commandEvent.channel, 1)
    }

    init {
        name = "list"
        aliases = arrayOf("playlist", "lists", "queue")
    }
}