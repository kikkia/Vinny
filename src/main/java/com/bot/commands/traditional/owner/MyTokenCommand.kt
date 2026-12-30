package com.bot.commands.traditional.owner

import com.bot.commands.traditional.OwnerCommand
import com.bot.db.OauthConfigDAO
import com.jagrosh.jdautilities.command.CommandEvent

class MyTokenCommand: OwnerCommand() {

    init {
        name = "mytoken"
    }

    override fun executeCommand(commandEvent: CommandEvent) {
        val dao = OauthConfigDAO.getInstance()
        val creds = dao.getOauthConfigs(commandEvent.author.id)
        if (creds.isEmpty()) {
            commandEvent.replyWarning("No tokens found.")
            return
        }
        val reply = if (creds.size == 1) {
            creds.first().accessToken
        } else {
            creds.joinToString("\n") { "${it.clientType.name}: ${it.accessToken}" }
        }
        commandEvent.reply(reply)
    }
}