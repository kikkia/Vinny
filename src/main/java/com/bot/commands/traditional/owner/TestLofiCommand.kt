package com.bot.commands.traditional.owner

import com.bot.commands.traditional.OwnerCommand
import com.bot.voice.radio.LofiRadioService
import com.jagrosh.jdautilities.command.CommandEvent

class TestLofiCommand : OwnerCommand() {

    init {
        name = "testlofi"
    }

    override fun executeCommand(commandEvent: CommandEvent) {
        val content = buildString {
            for (station in LofiRadioService.radioStations.values) {
                val title = station.getNowPlaying()?.title ?: "Nothing playing"
                append("${station.name} - $title\n")
            }
        }
        commandEvent.reply(if (content.isBlank()) "No radio stations loaded." else content)
    }
}