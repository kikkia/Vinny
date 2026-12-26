package com.bot.commands.slash.voice

import com.bot.commands.slash.ExtSlashCommandEvent
import com.jagrosh.jdautilities.commons.waiter.EventWaiter
import com.jagrosh.jdautilities.menu.ButtonEmbedPaginator
import java.util.concurrent.TimeUnit

class ListTracksSlashCommand(private val waiter: EventWaiter): VoiceSlashCommand() {

    // TODO: Bug: This crummy paginatior auto closes when only one page, we can hotwire that or smth
    init {
        this.name = "list-tracks"
        this.help = "Lists all tracks in the queue"
        postInit()
    }

    override fun runCommand(command: ExtSlashCommandEvent) {
        val conn = provider.getGuildVoiceConnection(command.guild!!.idLong)
        if (conn == null) {
            command.replyWarningTranslated("VOICE_NO_PLAYING_TRACK")
            return
        }
        val tracks = conn.getQueuedTracks()
        // Due to the button embed builder being crummy we cannot set items per page
        // So we can just do it ourselves
        val maxPageLength = 2000
        val pages = ArrayList<String>()
        var num = 1
        var page = truncateLine("**Now Playing:** ${conn.nowPlaying()}", maxPageLength)
        tracks.forEach { track ->
            val line = truncateLine(
                if (num == 1) "**Next:** $track" else "**$num:** $track",
                maxPageLength
            )
            if (num % 10 == 0 || page.length + 1 + line.length > maxPageLength) {
                pages.add(page)
                page = line
            } else {
                page += "\n$line"
            }
            num++
        }
        pages.add(page)
        ButtonEmbedPaginator.Builder()
            .setEventWaiter(waiter)
            .setFinalAction {}
            .setUsers(command.user)
            .setTimeout(1, TimeUnit.MINUTES)
            .setItems(*pages.toTypedArray())
            .setText("Queued tracks")
            .build()
            .paginate(command.hook, 1)
    }

    private fun truncateLine(line: String, maxLength: Int): String {
        return if (line.length > maxLength) line.take(maxLength - 3) + "..." else line
    }
}