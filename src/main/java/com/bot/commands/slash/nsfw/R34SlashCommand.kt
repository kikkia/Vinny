package com.bot.commands.slash.nsfw

import com.bot.commands.slash.ExtSlashCommandEvent
import com.bot.utils.R34Utils
import com.bot.utils.TheGreatCCPFilter.Companion.containsNoNoTags
import net.dv8tion.jda.api.components.actionrow.ActionRow
import net.dv8tion.jda.api.components.buttons.Button
import net.dv8tion.jda.api.entities.emoji.Emoji
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent
import net.dv8tion.jda.api.interactions.commands.Command.Choice
import net.dv8tion.jda.api.interactions.commands.OptionType
import net.dv8tion.jda.api.interactions.commands.build.OptionData

class R34SlashCommand: NsfwSlashCommand() {

    init {
        this.name = "rule34"
        this.help = "Posts rule 34 with given tags to the channel"
        this.options = listOf(
            OptionData(OptionType.STRING, "search", "What to search for", true, true)
        )
        postInit()
    }

    override fun runCommand(command: ExtSlashCommandEvent) {
        val search = command.optString("search")!!.replace(" ", "+");

        if (containsNoNoTags(search)) {
            command.replyWarningTranslated("DISCORD_BANNED_TERMS")
            return
        }
        val post = R34Utils.getPostForSearch(search)
        val refreshButtonId = "refresh-r34-$search"
        if (refreshButtonId.length <= 100) {
            val refreshButton = Button.primary(refreshButtonId, Emoji.fromUnicode("\uD83D\uDD04"))
            command.replyWithActionBar(post, ActionRow.of(refreshButton))
        } else {
            command.replyToCommand(post)
        }
    }

    override fun onAutoComplete(event: CommandAutoCompleteInteractionEvent?) {
        if (event == null) return
        val choices: List<Choice> = try {
            val value = event.focusedOption.value
            if (value.isBlank()) {
                emptyList()
            } else {
                toChoices(R34Utils.getAutocomplete(value))
            }
        } catch (_: Exception) {
            emptyList()
        }
        event.replyChoices(choices).queue({}, {})
        super.onAutoComplete(event)
    }

    companion object {
        @JvmStatic
        fun toChoices(pairs: List<Pair<String, String>>): List<Choice> {
            return pairs
                .filter { it.first.isNotBlank() && it.second.isNotBlank() }
                .take(25)
                .map { Choice(it.first.take(100), it.second.take(100)) }
        }
    }
}