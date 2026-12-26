package com.bot.commands.slash.voice

import com.bot.commands.slash.ExtSlashCommandEvent
import com.bot.db.PlaylistDAO
import com.bot.models.Playlist
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent
import net.dv8tion.jda.api.interactions.commands.Command.Choice
import net.dv8tion.jda.api.interactions.commands.OptionType
import net.dv8tion.jda.api.interactions.commands.build.OptionData

class DeletePlaylistSlashCommand: VoiceSlashCommand(false) {

    private val playlistDAO = PlaylistDAO.getInstance()

    init {
        this.name = "delete-playlist"
        this.help = "Deletes a selected playlist"
        this.options = listOf(OptionData(OptionType.INTEGER, "name", "The playlist to delete", true, true))
        postInit()
    }

    override fun runCommand(command: ExtSlashCommandEvent) {
        val id = command.optLong("name")
        val playlists = playlistDAO.getPlaylistsForUser(command.user.id).orEmpty()
        val toRemove = playlists.firstOrNull { it.id == id.toInt() }

        if (toRemove == null) {
            command.replyWarningTranslated("VOICE_PLAYLIST_NOT_FOUND")
            return
        }

        playlistDAO.removePlaylist(toRemove)

        command.replySuccessTranslated("VOICE_PLAYLIST_DELETED")
    }

    override fun onAutoComplete(event: CommandAutoCompleteInteractionEvent?) {
        if (event != null && event.focusedOption.name == "name") {
            val choices = try {
                val playlists = playlistDAO.getPlaylistsForUser(event.user.id).orEmpty()
                buildAutocompleteChoices(playlists, event.focusedOption.value)
            } catch (e: Exception) {
                logger.warning("Failed to build delete-playlist autocomplete choices", e)
                emptyList()
            }
            event.replyChoices(choices).queue({}, {})
        }
        super.onAutoComplete(event)
    }

    companion object {
        fun buildAutocompleteChoices(playlists: List<Playlist>, query: String): List<Choice> {
            val filtered = if (query.isNotBlank()) {
                playlists.filter { it.name.orEmpty().contains(query, ignoreCase = true) }
            } else {
                playlists
            }
            return filtered
                .take(25)
                .map {
                    val label = "${it.name.orEmpty()} - ${it.getTracks().orEmpty().size} tracks".take(100)
                    Choice(label, it.id.toLong())
                }
        }
    }
}