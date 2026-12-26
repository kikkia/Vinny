package com.bot.commands.slash.subscriptions

import com.bot.commands.slash.BaseSlashCommand
import com.bot.commands.slash.ExtSlashCommandEvent
import com.bot.db.RssDAO
import com.bot.models.RssChannelSubscription
import com.bot.utils.CommandCategories
import com.jagrosh.jdautilities.commons.waiter.EventWaiter
import com.jagrosh.jdautilities.menu.ButtonEmbedPaginator
import net.dv8tion.jda.api.interactions.commands.OptionType
import net.dv8tion.jda.api.interactions.commands.build.OptionData
import java.sql.SQLException
import java.util.concurrent.TimeUnit
import java.util.stream.Collectors

class SubscriptionsSlashCommand(private val waiter: EventWaiter) : BaseSlashCommand() {

    val rssDAO: RssDAO = RssDAO.getInstance()

    init {
        this.name = "subscriptions"
        this.help = "Lists active subscriptions"
        this.options = listOf(
            OptionData(OptionType.CHANNEL, "channel", "The channel to list subs for", false),
            OptionData(OptionType.BOOLEAN, "whole-guild", "Get subs for the whole guild", false)
        )
        this.category = CommandCategories.SUBSCRIPTION
    }

    override fun runCommand(command: ExtSlashCommandEvent) {
        val effectiveChannel = command.optMessageChannel("channel") ?: command.channel
        val wholeGuild = command.optBoolean("whole-guild")

        try {
            val subscriptions = if (wholeGuild) rssDAO.getSubscriptionsForGuild(command.guild!!.id)
                else rssDAO.getSubscriptionsForChannel(effectiveChannel.id)

            if (subscriptions.isEmpty()) {
                command.replyWarningTranslated("LIST_SUBSCRIPTION_NONE_FOUND")
                return
            }

            val strings = subscriptions.stream().map { obj: RssChannelSubscription -> obj.toEmbed() }
                .collect(Collectors.toList())
            val context = if (wholeGuild) command.guild!!.name else effectiveChannel.name
            ButtonEmbedPaginator.Builder()
                .setEventWaiter(waiter)
                .wrapPageEnds(true)
                .setUsers(command.user)
                .setTimeout(1, TimeUnit.MINUTES)
                .setItems(strings)
                .setText("Subscriptions in $context")
                .build()
                .paginate(command.hook, 1)
        } catch (throwable: SQLException) {
            logger.severe("Failed to get subs", throwable)
            throwable.printStackTrace()
            command.replyGenericError()
            return
        }
    }
}