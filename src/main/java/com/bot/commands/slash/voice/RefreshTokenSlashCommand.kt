package com.bot.commands.slash.voice

import com.bot.commands.slash.ExtSlashCommandEvent
import com.bot.db.OauthConfigDAO
import com.bot.exceptions.OauthRefreshException
import com.bot.utils.Oauth2Utils
import com.bot.utils.VinnyConfig

class RefreshTokenSlashCommand: VoiceSlashCommand() {
    private val oauthConfigDAO = OauthConfigDAO.getInstance()

    init {
        name = "refresh"
        help = "Manually refresh your voice credentials. This may help if you hit a lot of voice errors."
        postInit()
    }

    override fun runCommand(command: ExtSlashCommandEvent) {
        val voiceConfig = VinnyConfig.instance().voiceConfig
        val oauthConfigs = oauthConfigDAO.getOauthConfigs(command.user.id)
            .filter { voiceConfig.getOauthProperties(it.clientType) != null }
        if (oauthConfigs.isEmpty()) {
            command.replyWarningTranslated("VOICE_TOKEN_NOT_YET_SETUP")
            return
        }
        var refreshedAny = false
        var lastError: OauthRefreshException? = null
        for (config in oauthConfigs) {
            try {
                val refreshed = Oauth2Utils.refreshAccessToken(config)
                provider.updateOauthConfigForUser(refreshed, command.guild?.idLong)
                refreshedAny = true
            } catch (e: OauthRefreshException) {
                lastError = e
            }
        }
        if (!refreshedAny && lastError != null) {
            throw lastError
        }
        command.replySuccessTranslated("VOICE_TOKEN_REFRESHED")
    }
}