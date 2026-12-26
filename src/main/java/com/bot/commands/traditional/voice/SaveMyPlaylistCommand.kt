package com.bot.commands.traditional.voice

import com.bot.Bot
import com.bot.commands.traditional.VoiceCommand
import com.bot.db.PlaylistDAO
import com.bot.voice.BaseAudioTrack
import com.bot.voice.QueuedAudioTrack
import com.jagrosh.jdautilities.command.CommandEvent
import datadog.trace.api.Trace
import java.util.*

class SaveMyPlaylistCommand(private val bot: Bot) : VoiceCommand() {
    private val playlistDAO: PlaylistDAO

    init {
        name = "savemyplaylist"
        arguments = "Name"
        help = "Saves the current audio playlist as a playlist accessible for any server you are on."
        playlistDAO = PlaylistDAO.getInstance()
    }

    @Trace(operationName = "executeCommand", resourceName = "SaveMyPlaylist")
    override fun executeCommand(commandEvent: CommandEvent) {
        val args = commandEvent.args
        if (args.isEmpty()) {
            commandEvent.reply("You need to specify a name for the playlist.")
            return
        }
        val conn = guildVoiceProvider.getGuildVoiceConnection(commandEvent.guild.idLong)
        val nowPlaying = conn?.nowPlaying()

        if (conn == null || nowPlaying == null) {
            commandEvent.replyWarning("I am not playing any tracks.")
            return
        }

        val tracks = conn.getQueuedTracks()
        val trackList: MutableList<BaseAudioTrack> = LinkedList()

        trackList.add(nowPlaying)
        trackList.addAll(tracks)
        if (playlistDAO.createPlaylistForUser(commandEvent.author.id, args, trackList)) {
            commandEvent.reply("Playlist successfully created.")
        } else {
            commandEvent.reply("Something went wrong! Failed to create playlist.")
            metricsManager.markCommandFailed(this, commandEvent.author, commandEvent.guild)
        }
    }
}