package com.bot.consumers;

import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import net.dv8tion.jda.api.events.guild.member.GuildMemberJoinEvent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.stream.Collectors;

public class ReRoleConsumer implements Consumer<GuildMemberJoinEvent> {

    private final List<Long> roleIds;
    private final MessageChannel channel;

    public ReRoleConsumer(List<Role> roles, MessageChannel channel) {
        this(roles == null ? Collections.emptyList() : roles.stream()
                .filter(Objects::nonNull)
                .map(Role::getIdLong)
                .distinct()
                .collect(Collectors.toList()), channel, true);
    }

    private ReRoleConsumer(List<Long> roleIds, MessageChannel channel, boolean byIds) {
        this.roleIds = roleIds == null ? Collections.emptyList() : roleIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .collect(Collectors.toList());
        this.channel = channel;
    }

    public static ReRoleConsumer forRoleIds(List<Long> roleIds, MessageChannel channel) {
        return new ReRoleConsumer(roleIds, channel, true);
    }

    @Override
    public void accept(GuildMemberJoinEvent event) {
        Guild guild = event.getGuild();
        Member member = event.getMember();
        List<Role> rolesToAssign = roleIds.stream()
                .map(guild::getRoleById)
                .filter(r -> r != null && !r.isManaged() && guild.getSelfMember().canInteract(r))
                .collect(Collectors.toList());

        if (rolesToAssign.isEmpty()) {
            channel.sendMessage("Welcome back from the dead " + event.getUser().getAsMention() + ".").queue();
            return;
        }

        Map<Long, String> failedRoles = new ConcurrentHashMap<>();
        List<CompletableFuture<Void>> futures = new ArrayList<>(rolesToAssign.size());
        for (Role r : rolesToAssign) {
            CompletableFuture<Void> future = guild.addRoleToMember(member, r)
                    .submit()
                    .handle((v, ex) -> {
                        if (ex != null) {
                            failedRoles.put(r.getIdLong(), r.getName());
                        }
                        return null;
                    });
            futures.add(future);
        }

        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                .whenComplete((v, ex) -> {
                    StringBuilder sb = new StringBuilder();
                    sb.append("Welcome back from the dead ")
                            .append(event.getUser().getAsMention())
                            .append(". ");
                    if (failedRoles.size() == rolesToAssign.size()) {
                        sb.append("I tried to reassign your roles, but I was unable to reassign any :/");
                    } else if (!failedRoles.isEmpty()) {
                        sb.append("I tried to reassign your roles but failed to re-add ")
                                .append(failedRoles.values());
                    }
                    channel.sendMessage(sb.toString()).queue();
                });
    }
}