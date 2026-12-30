package com.bot.voice

import com.bot.db.models.OauthConfig
import net.dv8tion.jda.api.entities.Guild
import java.util.concurrent.ConcurrentHashMap

class GuildVoiceProvider {
    // TODO: LRU CACHE?
    private val guildVoiceConnections: ConcurrentHashMap<Long, GuildVoiceConnection> = ConcurrentHashMap()

    fun getGuildVoiceConnection(guild: Guild): GuildVoiceConnection {
        return guildVoiceConnections.computeIfAbsent(guild.idLong) {
            GuildVoiceConnection(guild)
        }
    }

    fun getGuildVoiceConnection(id: Long): GuildVoiceConnection? {
        return guildVoiceConnections[id]
    }

    fun getAll() : List<GuildVoiceConnection> {
        return guildVoiceConnections.values.toList()
    }

    fun remove(id: Long) {
        guildVoiceConnections.remove(id)
    }

    fun updateOauthConfigForUser(config: OauthConfig, guildId: Long? = null) {
        for (conn in guildVoiceConnections.values) {
            if (conn.getOauthConfig(config.clientType)?.userId == config.userId) {
                conn.updateOauthConfig(config)
            }
        }
        if (guildId != null) {
            val currentConn = guildVoiceConnections[guildId]
            if (currentConn != null && currentConn.getOauthConfig(config.clientType) == null) {
                currentConn.updateOauthConfig(config)
            }
        }
    }

    fun removeOauthConfigsForUser(userId: String) {
        for (conn in guildVoiceConnections.values) {
            conn.removeOauthConfigsForUser(userId)
        }
    }

    companion object {
        @Volatile private var instance: GuildVoiceProvider? = null
        fun getInstance(): GuildVoiceProvider =
            instance ?: synchronized(this) {
                instance ?: GuildVoiceProvider().also { instance = it }
            }
    }
}