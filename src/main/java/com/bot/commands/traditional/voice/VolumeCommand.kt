package com.bot.commands.traditional.voice

import com.bot.commands.traditional.VoiceCommand
import com.jagrosh.jdautilities.command.CommandEvent
import datadog.trace.api.Trace

class VolumeCommand : VoiceCommand() {
    init {
        name = "volume"
        arguments = "<Volume 1-200>"
        help = "Sets the players volume"
    }

    @Trace(operationName = "executeCommand", resourceName = "Volume")
    override fun executeCommand(commandEvent: CommandEvent) {
        val voiceConnection = guildVoiceProvider.getGuildVoiceConnection(commandEvent.guild.idLong)
        if (voiceConnection == null || !voiceConnection.isConnected()) {
            commandEvent.replyWarning("I am not connected to a voice channel.")
            return
        }
        val parsed = commandEvent.args.trim().split(Regex("\\s+")).firstOrNull()?.toIntOrNull()
        if (parsed == null) {
            commandEvent.replyWarning(
                """
    You can enter a volume between 0 and 200 to set.
    Current volume: ${voiceConnection.getVolume()}
    """.trimIndent()
            )
            return
        }
        try {
            voiceConnection.setVolume(parsed)
            commandEvent.reactSuccess()
        } catch (e: NumberFormatException) {
            commandEvent.replyWarning(
                """
    You can enter a volume between 0 and 200 to set.
    Current volume: ${voiceConnection.getVolume()}
    """.trimIndent()
            )
        }
    }
}