package com.bot.commands.traditional.general

import club.minnced.discord.webhook.send.WebhookMessage
import club.minnced.discord.webhook.send.WebhookMessageBuilder
import com.bot.commands.traditional.GeneralCommand
import com.bot.exceptions.ScheduledCommandFailedException
import com.bot.utils.FormattingUtils
import com.bot.utils.ScheduledCommandUtils
import com.jagrosh.jdautilities.command.CommandEvent
import datadog.trace.api.Trace

class SayCommand : GeneralCommand() {
    init {
        this.name = "say"
        this.help = "Repeat after you"
        this.arguments = "<Something to say>"
    }

    @Trace(operationName = "executeCommand", resourceName = "Say")
    override fun executeCommand(commandEvent: CommandEvent) {
        if (ScheduledCommandUtils.isScheduled(commandEvent)) {
            if (ScheduledCommandUtils.canUseWebhook(commandEvent.textChannel)) {
                try {
                    val webhook = ScheduledCommandUtils.getWebhookForChannel(commandEvent)
                    webhook.send(buildWebhookMessage(commandEvent))
                    return
                } catch (_: ScheduledCommandFailedException) {
                    // Fall through to normal channel message if allowed
                }
            }
            if (commandEvent.textChannel.canTalk()) {
                commandEvent.reply(FormattingUtils.cleanSayCommand(commandEvent))
            }
        } else {
            commandEvent.reply(FormattingUtils.cleanSayCommand(commandEvent))
        }
    }

    private fun buildWebhookMessage(event : CommandEvent) : WebhookMessage {
        val builder = WebhookMessageBuilder()
        builder.setContent(FormattingUtils.cleanSayCommand(event))
        builder.setAvatarUrl(event.selfUser.avatarUrl)
        builder.setUsername(event.selfMember.effectiveName)
        return builder.build()
    }
}
