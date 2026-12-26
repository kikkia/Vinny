package com.bot.commands.traditional.voice

import com.bot.commands.traditional.VoiceCommand
import com.bot.models.enums.RepeatMode
import com.jagrosh.jdautilities.command.CommandEvent
import datadog.trace.api.Trace

class RepeatCommand : VoiceCommand() {
    init {
        name = "repeat"
        arguments = "`all` for repeat all, `one` for repeat one, no input to disable repeat"
        help = "Toggles repeating the current track or all based on input"
    }

    @Trace(operationName = "executeCommand", resourceName = "Repeat")
    override fun executeCommand(commandEvent: CommandEvent) {
        val voiceConnection = guildVoiceProvider.getGuildVoiceConnection(commandEvent.guild.idLong)
        if (voiceConnection == null || !voiceConnection.isConnected()) {
            commandEvent.reply(commandEvent.client.warning + " I am not currently connected to voice.")
            return
        }
        var mode = RepeatMode.REPEAT_NONE
        if (commandEvent.args.equals("all", ignoreCase = true)) {
           mode = RepeatMode.REPEAT_ALL
        } else if (commandEvent.args.equals("one", ignoreCase = true)) {
            mode = RepeatMode.REPEAT_ONE
        }
        voiceConnection.setRepeatMode(mode)
        commandEvent.reply("${commandEvent.client.success} Set the repeat mode to ${mode.ezName}")

    }
}