package com.bot.utils

import club.minnced.discord.webhook.send.AllowedMentions
import club.minnced.discord.webhook.send.WebhookMessage
import club.minnced.discord.webhook.send.WebhookMessageBuilder
import com.bot.db.RssDAO
import com.bot.models.RssProvider
import com.bot.models.RssUpdate
import datadog.trace.api.Trace
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.Permission
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

class RssUtils {
    companion object {
        val logger by lazy { Logger(this::class.java.simpleName) }

        private data class NsfwCacheEntry(val nsfw: Boolean, val expiresAtMs: Long)

        private val nsfwCache = ConcurrentHashMap<String, NsfwCacheEntry>()
        private const val NSFW_CACHE_TTL_MS = 5 * 60 * 1000L
        private const val NSFW_CACHE_MAX_SIZE = 10_000

        @JvmStatic
        fun invalidateNsfwCache(subject: String, provider: Int) {
            nsfwCache.remove("$provider:$subject")
        }

        @JvmStatic
        fun clearNsfwCache() {
            nsfwCache.clear()
        }

        internal fun isSubscriptionNsfw(
            cleanedSubject: String,
            provider: Int,
            rssDAO: RssDAO = RssDAO.getInstance(),
            clock: () -> Long = { System.currentTimeMillis() },
            onError: ((String, Exception) -> Unit)? = null
        ): Boolean {
            val key = "$provider:$cleanedSubject"
            val now = clock()
            val cached = nsfwCache[key]
            if (cached != null && cached.expiresAtMs > now) {
                return cached.nsfw
            }
            val sub = try {
                rssDAO.getBySubjectAndProvider(cleanedSubject, provider)
            } catch (e: Exception) {
                val msg = "Failed to fetch RSS subscription NSFW status for $key"
                if (onError != null) {
                    onError(msg, e)
                } else {
                    logger.warning(msg, e)
                }
                return false
            }
            if (sub == null) {
                return false
            }
            if (nsfwCache.size >= NSFW_CACHE_MAX_SIZE) {
                nsfwCache.clear()
            }
            nsfwCache[key] = NsfwCacheEntry(sub.nsfw, now + NSFW_CACHE_TTL_MS)
            return sub.nsfw
        }

        @Trace(operationName = "SendRSSUpdate", resourceName = "Vinny-RSS")
        fun sendRssUpdate(rssUpdate: RssUpdate, jda : JDA) {
            // TODO: Cache RSS-Subscriptions to avoid extra db ops
            try {
                val channel = jda.getTextChannelById(rssUpdate.channel)
                if (channel == null) {
                    logger.warning("Failed to find text channel for RSS update ${rssUpdate.channel}")
                    return
                }

                // Like a dingus sometimes the subject has some shitty prefix FIX THIS BALMERS CURVE SHIT
                val cleanedSubject = rssUpdate.subject
                        .replace("**VINNY**RT", "")
                        .replace("**VINNY**Live", "")

                if (!channel.isNSFW &&
                        isSubscriptionNsfw(cleanedSubject, rssUpdate.provider)) {
                    if (channel.canTalk()) {
                        channel.sendMessage(ConstantStrings.RSS_NSFW_DENY).queue()
                    }
                    return
                }

                if (!channel.guild.selfMember.hasPermission(channel, Permission.VIEW_CHANNEL, Permission.MANAGE_WEBHOOKS)) {
                    if (channel.canTalk()) {
                        channel.sendMessage("WARNING: I don't have the `MANAGE_WEBHOOKS` permission. Please give me this permission " +
                                "to allow Scheduled commands and Subscriptions to work correctly").queue()
                    }
                } else {
                    val webhook = ScheduledCommandUtils.getWebhookForChannel(channel)
                    when (RssProvider.getProvider(rssUpdate.provider)) {
                        RssProvider.REDDIT -> {
                            webhook.send(buildMessage("New post in ***${rssUpdate.displayName}***" +
                                    "\nhttps://reddit.com${rssUpdate.url}", jda))
                        }
                        RssProvider.TWITTER -> {
                            val msg = if (rssUpdate.subject.startsWith("**VINNY**RT")) {
                                "New retweet from ***${rssUpdate.displayName}"
                            } else {
                                "New tweet from ***${rssUpdate.displayName}"
                            }
                            webhook.send(buildMessage("$msg***\n" + rssUpdate.url, jda))
                        }
                        RssProvider.CHAN -> {
                            webhook.send(buildMessage("New thread in ***${rssUpdate.displayName}***\n" +
                                    rssUpdate.url, jda))
                        }
                        RssProvider.YOUTUBE -> {
                            val msg = if (rssUpdate.subject.startsWith("**VINNY**Live")) {
                                "***${rssUpdate.displayName}*** has started streaming!\n" +
                                        rssUpdate.url
                            } else {
                                "New video posted from ***${rssUpdate.displayName}***\n" +
                                        rssUpdate.url
                            }
                            webhook.send(buildMessage(msg, jda))
                        }
                        RssProvider.TWITCH -> {
                            val msg = "***${rssUpdate.displayName}*** just went live on twitch! ${rssUpdate.url}"
                            webhook.send(buildMessage(msg, jda))
                        }
                        RssProvider.BLUESKY -> {
                            val msg = "***${rssUpdate.displayName}*** just posted on bluesky: ${rssUpdate.url}"
                            webhook.send(buildMessage(msg, jda))
                        }
                        else -> { // other
                            logger.warning("Invalid provider for rss event: ```$rssUpdate```")
                        }
                    }
                }
            } catch (e: Exception) {
                logger.severe("Failed to post rss update subject: ${rssUpdate.subject}, Provider: ${rssUpdate.provider}", e)
            }
        }

        fun mapJsonToUpdate(json: JSONObject) : RssUpdate {
            return RssUpdate(
                    json.getString("channel"),
                    json.getString("url"),
                    json.getInt("provider"),
                    json.getString("subject"),
                    json.getString("displayName")
            )
        }

        fun buildMessage(msg: String, jda: JDA) :WebhookMessage {
            return WebhookMessageBuilder()
                    .setUsername("Vinny")
                    .setAvatarUrl(jda.selfUser.avatarUrl)
                    .setContent(msg)
                    .setAllowedMentions(AllowedMentions.none())
                    .build()
        }

        @JvmStatic
        fun isSubredditValid(name: String) : Boolean {
            return  !(name.length > 21 ||  name[0] == '_' || !Regex("[A-Za-z0-9_]").replace(name, "").isEmpty())
        }

        @JvmStatic
        fun isTwitterHandleValid(handle: String) : Boolean {
            return handle.matches(Regex("^[a-zA-Z0-9_]+\$")) && handle.length < 16
        }

        @JvmStatic
        fun isBlueSkyHandleValid(handle: String): Boolean {
            val regex = "([a-zA-Z0-9_\\-\\.]+)$".toRegex()
            return handle.isNotEmpty() && handle.matches(regex)
        }
    }
}