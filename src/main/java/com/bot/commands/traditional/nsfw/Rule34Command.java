package com.bot.commands.traditional.nsfw;

import club.minnced.discord.webhook.WebhookClient;
import club.minnced.discord.webhook.send.WebhookMessage;
import club.minnced.discord.webhook.send.WebhookMessageBuilder;
import com.bot.commands.traditional.NSFWCommand;
import com.bot.exceptions.ScheduledCommandFailedException;
import com.bot.exceptions.newstyle.UserVisibleException;
import com.bot.utils.R34Utils;
import com.bot.utils.ScheduledCommandUtils;
import com.bot.utils.TheGreatCCPFilter;
import com.jagrosh.jdautilities.command.CommandEvent;
import datadog.trace.api.Trace;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.emoji.Emoji;

public class Rule34Command extends NSFWCommand {

    public Rule34Command() {
        this.name = "r34";
        this.aliases = new String[]{"rule34"};
        this.arguments = "<tags to search for>";
        this.help = "Gets rule 34 for the given tags";
    }

    @Override
    @Trace(operationName = "executeCommand", resourceName = "rule34")
    protected void executeCommand(CommandEvent commandEvent) {
        // Skip early if scheduled in a channel we cannot deliver to at all
        if (ScheduledCommandUtils.isScheduled(commandEvent)
                && !ScheduledCommandUtils.canDeliverToChannel(commandEvent.getTextChannel())) {
            return;
        }

        // This stuff is against discord ToS
        if (TheGreatCCPFilter.Companion.containsNoNoTags(commandEvent.getArgs())) {
            commandEvent.replyWarning("The search terms contain tags that are banned on discord, so I can't post them here.");
            return;
        }

        String args = commandEvent.getArgs().replaceAll(" ", "+");
        String selected;
        try {
            selected = R34Utils.getPostForSearch(args);
        } catch (UserVisibleException e) {
            commandEvent.reply(commandEvent.getClient().getWarning() + " I couldn't find any results for that search.");
            return;
        } catch (Exception e) {
            logger.severe("Something went wrong getting r34 post: ", e);
            commandEvent.reply(commandEvent.getClient().getError() + " Something went wrong getting the image, please try again.");
            metricsManager.markCommandFailed(this, commandEvent.getAuthor(), commandEvent.getGuild());
            return;
        }
        if (ScheduledCommandUtils.isScheduled(commandEvent)) {
            if (ScheduledCommandUtils.canUseWebhook(commandEvent.getTextChannel())) {
                try {
                    WebhookClient client = ScheduledCommandUtils.getWebhookForChannel(commandEvent);
                    client.send(buildWebhookMessage(selected, commandEvent));
                    return;
                } catch (ScheduledCommandFailedException e) {
                    // Fall through to normal channel message if allowed
                }
            }
            if (commandEvent.getTextChannel().canTalk()) {
                commandEvent.getChannel().sendMessage(selected).queue();
            }
        } else {
            String refreshButtonId = "refresh-r34-" + args;
            if (refreshButtonId.length() <= 100) {
                Button refresh = Button.primary(refreshButtonId, Emoji.fromUnicode("\uD83D\uDD04"));
                commandEvent.getChannel().sendMessage(selected).addComponents(ActionRow.of(refresh)).queue();
            } else {
                commandEvent.getChannel().sendMessage(selected).queue();
            }
        }
    }

    private WebhookMessage buildWebhookMessage(String selected, CommandEvent commandEvent) {
        WebhookMessageBuilder builder = new WebhookMessageBuilder();
        builder.setAvatarUrl(commandEvent.getSelfUser().getAvatarUrl());
        builder.setUsername(commandEvent.getSelfMember().getEffectiveName());
        builder.setContent(selected);
        return builder.build();
    }
}
