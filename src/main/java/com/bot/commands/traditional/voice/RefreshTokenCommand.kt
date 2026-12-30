package com.bot.commands.traditional.voice

import com.bot.commands.traditional.GeneralCommand
import com.bot.db.OauthConfigDAO
import com.bot.exceptions.OauthRefreshException
import com.bot.utils.Oauth2Utils
import com.bot.utils.VinnyConfig
import com.bot.voice.GuildVoiceProvider
import com.jagrosh.jdautilities.command.CommandEvent

class RefreshTokenCommand: GeneralCommand() {
    private val oauthConfigDAO = OauthConfigDAO.getInstance()
    private val voiceProvider = GuildVoiceProvider.getInstance()
    init {
        name = "refresh"
        help = "Manually refresh your voice credentials. This may help if you hit a lot of voice errors."
        guildOnly = true
    }

    override fun executeCommand(commandEvent: CommandEvent?) {
        val voiceConfig = VinnyConfig.instance().voiceConfig
        val oauthConfigs = oauthConfigDAO.getOauthConfigs(commandEvent!!.author.id)
            .filter { voiceConfig.getOauthProperties(it.clientType) != null }
        if (oauthConfigs.isEmpty()) {
            commandEvent.replyWarning("You have not signed in yet. Use the `~login` command to initially sign in.")
            return
        }
        var refreshedAny = false
        var lastError: OauthRefreshException? = null
        for (config in oauthConfigs) {
            try {
                val refreshed = Oauth2Utils.refreshAccessToken(config)
                voiceProvider.updateOauthConfigForUser(refreshed, commandEvent.guild.idLong)
                refreshedAny = true
            } catch (e: OauthRefreshException) {
                lastError = e
            }
        }
        if (!refreshedAny && lastError != null) {
            throw lastError
        }
        commandEvent.reactSuccess()
    }
}