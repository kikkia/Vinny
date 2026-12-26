package com.bot.commands.slash.voice

import com.bot.commands.slash.ExtSlashCommandEvent
import com.bot.db.PlaylistDAO
import com.bot.models.Playlist
import com.jagrosh.jdautilities.commons.waiter.EventWaiter
import com.jagrosh.jdautilities.menu.ButtonEmbedPaginator
import java.util.concurrent.TimeUnit
import java.util.stream.Collectors

class ListPlaylistsSlashCommand(private val waiter: EventWaiter): VoiceSlashCommand() {
    private val playlistDAO = PlaylistDAO.getInstance()

    init {
        this.name = "playlists"
        this.help = "Lists all playlists you can use"
        postInit()
    }

    override fun runCommand(command: ExtSlashCommandEvent) {
        val playlists = playlistDAO.getPlaylistsForGuild(command.guild!!.id)
        playlists.addAll(playlistDAO.getPlaylistsForUser(command.user.id))

        if (playlists.isEmpty()) {
            command.replyWarningTranslated("VOICE_PLAYLIST_NONE_FOUND")
            return
        }

        val list = playlists.stream().map { obj: Playlist ->
            val scope = if (obj.ownerID == command.user.id) "Your" else "Guild"
            "$scope $obj"
        }.collect(Collectors.toList())
        ButtonEmbedPaginator.Builder()
            .setEventWaiter(waiter)
            .wrapPageEnds(true)
            .setUsers(command.user)
            .setTimeout(1, TimeUnit.MINUTES)
            .setItems(*list.toTypedArray())
            .setText("Playlists available")
            .build()
            .paginate(command.hook, 1)
    }
}