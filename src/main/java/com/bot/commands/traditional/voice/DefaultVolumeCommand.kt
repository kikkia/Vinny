package com.bot.commands.traditional.voice

import com.bot.commands.traditional.ModerationCommand
import com.bot.voice.GuildVoiceProvider
import com.jagrosh.jdautilities.command.CommandEvent
import datadog.trace.api.Trace

class DefaultVolumeCommand : ModerationCommand() {

    init {
        name = "dvolume"
        arguments = "<Volume 1-200>"
        help = "Sets the default volume for the server"
    }

    @Trace(operationName = "executeCommand", resourceName = "dvolume")
    override fun executeCommand(commandEvent: CommandEvent) {
        val parsed = commandEvent.args.trim().split(Regex("\\s+")).firstOrNull()?.toIntOrNull()
        if (parsed == null || parsed > 200 || parsed < 0) {
            commandEvent.reply(commandEvent.client.warning + " You must enter a volume between 0 and 200")
            return
        }
        try {
            if (!guildDAO.updateGuildVolume(commandEvent.guild.id, parsed)) {
                commandEvent.reply(commandEvent.client.error + " Something went wrong updating the default volume.")
                metricsManager.markCommandFailed(this, commandEvent.author, commandEvent.guild)
                return
            }
            GuildVoiceProvider.getInstance().getGuildVoiceConnection(commandEvent.guild.idLong)?.setVolume(parsed)
            commandEvent.reactSuccess()
        } catch (e: NumberFormatException) {
            commandEvent.reply(commandEvent.client.warning + " You must enter a volume between 0 and 200")
        }
    }
}