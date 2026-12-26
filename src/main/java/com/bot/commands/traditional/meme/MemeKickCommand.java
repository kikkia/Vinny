package com.bot.commands.traditional.meme;

import com.bot.commands.traditional.MemeCommand;
import com.bot.consumers.ReRoleConsumer;
import com.jagrosh.jdautilities.command.CommandEvent;
import com.jagrosh.jdautilities.commons.waiter.EventWaiter;
import datadog.trace.api.Trace;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Invite;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.PrivateChannel;
import net.dv8tion.jda.api.events.guild.member.GuildMemberJoinEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

public class MemeKickCommand extends MemeCommand {

    private final EventWaiter waiter;

    public MemeKickCommand(EventWaiter waiter) {
        this.name = "memekick";
        this.help = "Kicks a user and sends them an invite to get back if possible. (Also reassigns roles)";
        this.arguments = "@user";
        this.botPermissions = new Permission[]{Permission.KICK_MEMBERS, Permission.CREATE_INSTANT_INVITE, Permission.MANAGE_ROLES};
        this.userPermissions = new Permission[]{Permission.KICK_MEMBERS};
        this.canSchedule = false;

        this.waiter = waiter;
    }

    public static boolean matchesRejoin(GuildMemberJoinEvent e, long guildId, long userId) {
        return e.getGuild().getIdLong() == guildId && e.getUser().getIdLong() == userId;
    }

    @Override
    @Trace(operationName = "executeCommand", resourceName = "Memekick")
    protected void executeCommand(CommandEvent commandEvent) {
        if (!commandEvent.isFromType(ChannelType.TEXT)) {
            commandEvent.replyWarning("Memekick can only be used in normal text channels.");
            return;
        }

        List<User> targets = new ArrayList<>(commandEvent.getMessage().getMentions().getUsers());
        targets.remove(commandEvent.getSelfUser());
        if (targets.isEmpty()) {
            commandEvent.replyWarning("You must specify at least one user to memekick");
            return;
        }

        int kickedCount = 0;
        for (User user : targets) {
            if (user.isBot()) {
                commandEvent.replyWarning("I will not memekick bots");
                continue;
            }

            Member member = commandEvent.getGuild().getMember(user);
            if (member == null) {
                commandEvent.replyWarning("That user is not in this server.");
                continue;
            }
            if (member.isOwner()) {
                commandEvent.replyWarning("I cannot memekick the server owner.");
                continue;
            }
            if (member.equals(commandEvent.getMember())) {
                commandEvent.replyWarning("You cannot memekick yourself.");
                continue;
            }
            if (!commandEvent.getMember().canInteract(member)) {
                commandEvent.replyWarning("You do not have a high enough role to memekick " + member.getEffectiveName());
                continue;
            }
            if (!commandEvent.getSelfMember().canInteract(member)) {
                commandEvent.replyWarning("I do not have a high enough role to memekick " + member.getEffectiveName());
                continue;
            }

            Invite invite = commandEvent.getTextChannel().createInvite()
                    .setMaxUses(1)
                    .setMaxAge(1L, TimeUnit.DAYS)
                    .complete();
            try {
                PrivateChannel channel = user.openPrivateChannel().complete();
                channel.sendMessage(invite.getUrl()).complete();
            } catch (Exception e) {
                invite.delete().queue(v -> {}, err -> {});
                commandEvent.replyWarning("Will not meme kick user: " + user.getEffectiveName()
                        + " because I cannot send them an invite to get back");
                continue;
            }

            List<Long> roleIds = member.getRoles().stream()
                    .filter(r -> !r.isManaged() && commandEvent.getSelfMember().canInteract(r))
                    .map(Role::getIdLong)
                    .collect(Collectors.toList());

            try {
                member.kick().reason("Memekicked by " + commandEvent.getAuthor().getName()).complete();
            } catch (Exception e) {
                invite.delete().queue(v -> {}, err -> {});
                commandEvent.replyWarning("Failed to kick " + member.getEffectiveName()
                        + " make sure the Vinny role is higher on the role hierarchy");
                continue;
            }

            long guildId = commandEvent.getGuild().getIdLong();
            long targetUserId = user.getIdLong();
            waiter.waitForEvent(GuildMemberJoinEvent.class,
                    e -> matchesRejoin(e, guildId, targetUserId),
                    ReRoleConsumer.forRoleIds(roleIds, commandEvent.getTextChannel()),
                    1, TimeUnit.DAYS, () -> {});
            kickedCount++;
        }

        if (kickedCount > 0) {
            commandEvent.reactSuccess();
        }
    }
}
