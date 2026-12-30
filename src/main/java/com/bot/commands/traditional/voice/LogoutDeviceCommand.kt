package com.bot.commands.traditional.voice

import com.bot.commands.traditional.GeneralCommand
import com.bot.db.OauthConfigDAO
import com.bot.voice.GuildVoiceProvider
import com.jagrosh.jdautilities.command.CommandEvent
import com.jagrosh.jdautilities.command.CooldownScope

class LogoutDeviceCommand : GeneralCommand() {
    private val oauthConfigDAO = OauthConfigDAO.getInstance()
    init {
        name = "logout"
        help = "Logs out of your account used by Vinny to play from popular video sources."
        aliases = arrayOf("signout")
        cooldown = 10
        cooldownScope = CooldownScope.USER
        guildOnly = true
    }

    override fun executeCommand(commandEvent: CommandEvent?) {
        val userId = commandEvent!!.author.id
        val configs = oauthConfigDAO.getOauthConfigs(userId)
        if (configs.isEmpty()) {
            commandEvent.replyWarning("I could not find any logged in account for you.")
            return
        }
        oauthConfigDAO.removeConfig(userId)
        GuildVoiceProvider.getInstance().removeOauthConfigsForUser(userId)
        commandEvent.reactSuccess()
    }
}