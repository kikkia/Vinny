package com.bot.commands.slash.voice

import com.bot.commands.slash.ExtSlashCommandEvent
import com.bot.db.OauthConfigDAO

class LogoutSlashCommand: VoiceSlashCommand(false) {
    private val oauthConfigDAO = OauthConfigDAO.getInstance()

    init {
        this.name = "logout"
        this.help = "Removes voice account you have logged in"
        postInit()
    }

    override fun runCommand(command: ExtSlashCommandEvent) {
        val configs = oauthConfigDAO.getOauthConfigs(command.user.id)
        if (configs.isEmpty()) {
            command.replyWarning("I could not find any logged in account for you.")
            return
        }
        oauthConfigDAO.removeConfig(command.user.id)
        provider.removeOauthConfigsForUser(command.user.id)
        command.replySuccess("Successfully signed out")
    }
}