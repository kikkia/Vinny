package com.bot.commands.slash.voice

import com.bot.commands.slash.ExtSlashCommandEvent
import com.bot.db.PlaylistDAO
import com.bot.i18n.Translator
import com.bot.models.Playlist
import net.dv8tion.jda.api.components.actionrow.ActionRow
import net.dv8tion.jda.api.components.selections.StringSelectMenu

class LoadPlaylistSlashCommand: VoiceSlashCommand() {

    private val playlistDAO = PlaylistDAO.getInstance()

    public override val ephemeral: Boolean
        get() = true

    init {
        this.name = "load-playlist"
        this.help = "Select and play a saved playlist"
        postInit()
    }

    override fun runCommand(command: ExtSlashCommandEvent) {
        val guildPlaylists = playlistDAO.getPlaylistsForGuild(command.guild!!.id).orEmpty()
        val userPlaylists = playlistDAO.getPlaylistsForUser(command.user.id).orEmpty()
        val playlists = (guildPlaylists + userPlaylists).distinctBy { it.id }
        if (playlists.isEmpty()) {
            command.replyWarningTranslated("NO_SAVED_PLAYLISTS_FOUND")
            return
        }
        val selectMenu = buildPlaylistSelectMenu(command.user.id, playlists, command.userLocale.locale, translator)
        command.replyTranslatedWithActionBar("CHOOSE_PLAYLIST", ActionRow.of(selectMenu), true)
    }

    companion object {
        fun buildPlaylistSelectMenu(
            userId: String,
            playlists: List<Playlist>,
            locale: String,
            translator: Translator.BotTranslator
        ): StringSelectMenu {
            val selectBuilder = StringSelectMenu.create("loadplaylist-$userId")
            for (p in playlists.distinctBy { it.id }.take(25)) {
                val trackCount = p.getTracks().orEmpty().size.toString()
                val desc = if (p.ownerID == userId)
                    translator.translate("YOUR_PLAYLIST", locale, trackCount)
                else
                    translator.translate("GUILD_PLAYLIST", locale, trackCount)

                val label = (p.name?.takeIf { it.isNotBlank() } ?: "Playlist #${p.id}").take(100)
                selectBuilder.addOption(label, p.id.toString(), desc.take(100))
            }
            return selectBuilder.build()
        }
    }
}