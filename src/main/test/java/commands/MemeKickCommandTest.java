package commands;

import com.bot.commands.traditional.BaseCommand;
import com.bot.commands.traditional.meme.MemeKickCommand;
import com.bot.consumers.ReRoleConsumer;
import com.bot.db.GuildDAO;
import com.bot.db.MembershipDAO;
import com.bot.db.UserDAO;
import com.bot.i18n.Translator;
import com.bot.metrics.MetricsManager;
import com.bot.utils.Logger;
import com.jagrosh.jdautilities.command.CommandEvent;
import com.jagrosh.jdautilities.commons.waiter.EventWaiter;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Invite;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Mentions;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.SelfUser;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.PrivateChannel;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import net.dv8tion.jda.api.events.guild.member.GuildMemberJoinEvent;
import net.dv8tion.jda.api.requests.restaction.AuditableRestAction;
import net.dv8tion.jda.api.requests.restaction.CacheRestAction;
import net.dv8tion.jda.api.requests.restaction.InviteAction;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

public class MemeKickCommandTest {

    private static final long GUILD_ID = 100L;
    private static final long TARGET_USER_ID = 200L;

    @Test
    public void testConstructorSetsNotSchedulableAndManageRolesPermission() throws Exception {
        EventWaiter waiter = mock(EventWaiter.class);
        Field metricsField = MetricsManager.class.getDeclaredField("instance");
        metricsField.setAccessible(true);
        Object previousMetrics = metricsField.get(null);
        Field translatorField = Translator.class.getDeclaredField("instance");
        translatorField.setAccessible(true);
        Object previousTranslator = translatorField.get(null);

        MemeKickCommand command = null;
        try (MockedStatic<MembershipDAO> mDao = mockStatic(MembershipDAO.class);
             MockedStatic<GuildDAO> gDao = mockStatic(GuildDAO.class);
             MockedStatic<UserDAO> uDao = mockStatic(UserDAO.class);
             MockedConstruction<Logger> ignoredLogger = mockConstruction(Logger.class)) {
            metricsField.set(null, mock(MetricsManager.class));
            translatorField.set(null, mock(Translator.BotTranslator.class));
            mDao.when(MembershipDAO::getInstance).thenReturn(mock(MembershipDAO.class));
            gDao.when(GuildDAO::getInstance).thenReturn(mock(GuildDAO.class));
            uDao.when(UserDAO::getInstance).thenReturn(mock(UserDAO.class));

            command = new MemeKickCommand(waiter);

            assertFalse(command.canSchedule);
            List<Permission> botPermissions = Arrays.asList(command.getBotPermissions());
            assertTrue(botPermissions.contains(Permission.KICK_MEMBERS));
            assertTrue(botPermissions.contains(Permission.CREATE_INSTANT_INVITE));
            assertTrue(botPermissions.contains(Permission.MANAGE_ROLES));
        } finally {
            metricsField.set(null, previousMetrics);
            translatorField.set(null, previousTranslator);
            if (command != null) {
                Field schedulerField = BaseCommand.class.getDeclaredField("commandCleanupScheduler");
                schedulerField.setAccessible(true);
                ScheduledExecutorService scheduler = (ScheduledExecutorService) schedulerField.get(command);
                if (scheduler != null) {
                    scheduler.shutdownNow();
                }
            }
        }
    }

    @Test
    public void testCallerCannotInteractBlocksInviteDmAndKick() throws Exception {
        Fixture f = new Fixture();
        when(f.caller.canInteract(f.target)).thenReturn(false);

        invokeExecuteCommand(f.command, f.event);

        verify(f.textChannel, never()).createInvite();
        verify(f.targetUser, never()).openPrivateChannel();
        verify(f.target, never()).kick();
        verifyNoInteractions(f.waiter);
        verify(f.event, never()).reactSuccess();
        verify(f.event).replyWarning(anyString());
    }

    @Test
    public void testSelfCannotInteractBlocksInvite() throws Exception {
        Fixture f = new Fixture();
        when(f.selfMember.canInteract(f.target)).thenReturn(false);

        invokeExecuteCommand(f.command, f.event);

        verify(f.textChannel, never()).createInvite();
        verify(f.targetUser, never()).openPrivateChannel();
        verify(f.target, never()).kick();
        verifyNoInteractions(f.waiter);
        verify(f.event, never()).reactSuccess();
        verify(f.event).replyWarning(anyString());
    }

    @Test
    public void testTargetNotInGuildBlocksInvite() throws Exception {
        Fixture f = new Fixture();
        when(f.guild.getMember(f.targetUser)).thenReturn(null);

        invokeExecuteCommand(f.command, f.event);

        verify(f.textChannel, never()).createInvite();
        verify(f.targetUser, never()).openPrivateChannel();
        verifyNoInteractions(f.waiter);
        verify(f.event, never()).reactSuccess();
        verify(f.event).replyWarning(anyString());
    }

    @Test
    public void testTargetIsOwnerBlocksInvite() throws Exception {
        Fixture f = new Fixture();
        when(f.target.isOwner()).thenReturn(true);

        invokeExecuteCommand(f.command, f.event);

        verify(f.textChannel, never()).createInvite();
        verify(f.targetUser, never()).openPrivateChannel();
        verify(f.target, never()).kick();
        verifyNoInteractions(f.waiter);
        verify(f.event, never()).reactSuccess();
        verify(f.event).replyWarning(anyString());
    }

    @Test
    public void testSelfKickBlocksInvite() throws Exception {
        Fixture f = new Fixture();
        when(f.event.getMember()).thenReturn(f.target);

        invokeExecuteCommand(f.command, f.event);

        verify(f.textChannel, never()).createInvite();
        verify(f.targetUser, never()).openPrivateChannel();
        verify(f.target, never()).kick();
        verifyNoInteractions(f.waiter);
        verify(f.event, never()).reactSuccess();
        verify(f.event).replyWarning(anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testClosedDmDeletesInviteAndNeverKicks() throws Exception {
        Fixture f = new Fixture();

        InviteAction inviteAction = mock(InviteAction.class);
        Invite invite = mock(Invite.class);
        AuditableRestAction<Void> deleteAction = mock(AuditableRestAction.class);
        CacheRestAction<PrivateChannel> openDmAction = mock(CacheRestAction.class);
        PrivateChannel dmChannel = mock(PrivateChannel.class);
        MessageCreateAction sendAction = mock(MessageCreateAction.class);

        when(f.textChannel.createInvite()).thenReturn(inviteAction);
        when(inviteAction.setMaxUses(1)).thenReturn(inviteAction);
        when(inviteAction.setMaxAge(anyLong(), any(TimeUnit.class))).thenReturn(inviteAction);
        when(inviteAction.complete()).thenReturn(invite);
        when(invite.getUrl()).thenReturn("https://discord.gg/test");
        when(invite.delete()).thenReturn(deleteAction);

        when(f.targetUser.openPrivateChannel()).thenReturn(openDmAction);
        when(openDmAction.complete()).thenReturn(dmChannel);
        when(dmChannel.sendMessage("https://discord.gg/test")).thenReturn(sendAction);
        when(sendAction.complete()).thenThrow(new RuntimeException("Cannot send messages to this user"));

        invokeExecuteCommand(f.command, f.event);

        verify(invite).delete();
        verify(deleteAction).queue(any(), any());
        verify(f.target, never()).kick();
        verifyNoInteractions(f.waiter);
        verify(f.event, never()).reactSuccess();
        verify(f.event).replyWarning(anyString());
    }

    @Test
    public void testMatchesRejoinRequiresMatchingGuildAndUser() {
        GuildMemberJoinEvent matching = mockJoinEvent(GUILD_ID, TARGET_USER_ID);
        GuildMemberJoinEvent wrongGuild = mockJoinEvent(GUILD_ID + 1, TARGET_USER_ID);
        GuildMemberJoinEvent wrongUser = mockJoinEvent(GUILD_ID, TARGET_USER_ID + 1);
        GuildMemberJoinEvent wrongBoth = mockJoinEvent(GUILD_ID + 1, TARGET_USER_ID + 1);

        assertTrue(MemeKickCommand.matchesRejoin(matching, GUILD_ID, TARGET_USER_ID));
        assertFalse(MemeKickCommand.matchesRejoin(wrongGuild, GUILD_ID, TARGET_USER_ID));
        assertFalse(MemeKickCommand.matchesRejoin(wrongUser, GUILD_ID, TARGET_USER_ID));
        assertFalse(MemeKickCommand.matchesRejoin(wrongBoth, GUILD_ID, TARGET_USER_ID));
    }

    @Test
    public void testReRoleConsumerWithEmptyRolesSendsWelcomeWithoutFailureText() {
        Guild guild = mock(Guild.class);
        Member member = mock(Member.class);
        User user = mock(User.class);
        MessageChannel channel = mock(MessageChannel.class);
        MessageCreateAction sendAction = mock(MessageCreateAction.class);
        GuildMemberJoinEvent event = mock(GuildMemberJoinEvent.class);

        when(event.getGuild()).thenReturn(guild);
        when(event.getMember()).thenReturn(member);
        when(event.getUser()).thenReturn(user);
        when(user.getAsMention()).thenReturn("<@200>");
        when(channel.sendMessage(anyString())).thenReturn(sendAction);

        ReRoleConsumer consumer = ReRoleConsumer.forRoleIds(Collections.emptyList(), channel);
        consumer.accept(event);

        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(channel).sendMessage(captor.capture());
        verify(sendAction).queue();
        verify(guild, never()).addRoleToMember(any(), any());

        String message = captor.getValue();
        assertTrue(message.contains("Welcome back from the dead <@200>."));
        assertFalse(message.contains("unable to reassign any"));
        assertFalse(message.contains("failed to re-add"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testReRoleConsumerSameNameRolesTracksFailuresByIdNonBlocking() {
        Guild guild = mock(Guild.class);
        SelfMember selfMember = mock(SelfMember.class);
        Member member = mock(Member.class);
        User user = mock(User.class);
        MessageChannel channel = mock(MessageChannel.class);
        MessageCreateAction sendAction = mock(MessageCreateAction.class);
        GuildMemberJoinEvent event = mock(GuildMemberJoinEvent.class);

        Role role1 = mock(Role.class);
        when(role1.getIdLong()).thenReturn(11L);
        when(role1.getName()).thenReturn("Duplicate");
        when(role1.isManaged()).thenReturn(false);

        Role role2 = mock(Role.class);
        when(role2.getIdLong()).thenReturn(22L);
        when(role2.getName()).thenReturn("Duplicate");
        when(role2.isManaged()).thenReturn(false);

        when(event.getGuild()).thenReturn(guild);
        when(event.getMember()).thenReturn(member);
        when(event.getUser()).thenReturn(user);
        when(user.getAsMention()).thenReturn("<@200>");
        when(guild.getSelfMember()).thenReturn(selfMember);
        when(guild.getRoleById(11L)).thenReturn(role1);
        when(guild.getRoleById(22L)).thenReturn(role2);
        when(selfMember.canInteract(role1)).thenReturn(true);
        when(selfMember.canInteract(role2)).thenReturn(true);

        AuditableRestAction<Void> addRole1 = mock(AuditableRestAction.class);
        AuditableRestAction<Void> addRole2 = mock(AuditableRestAction.class);
        CompletableFuture<Void> future1 = new CompletableFuture<>();
        CompletableFuture<Void> future2 = new CompletableFuture<>();

        when(guild.addRoleToMember(member, role1)).thenReturn(addRole1);
        when(guild.addRoleToMember(member, role2)).thenReturn(addRole2);
        when(addRole1.submit()).thenReturn(future1);
        when(addRole2.submit()).thenReturn(future2);
        when(channel.sendMessage(anyString())).thenReturn(sendAction);

        ReRoleConsumer consumer = ReRoleConsumer.forRoleIds(Arrays.asList(11L, 22L), channel);
        consumer.accept(event);

        verify(guild).addRoleToMember(member, role1);
        verify(guild).addRoleToMember(member, role2);
        verify(channel, never()).sendMessage(anyString());

        future1.complete(null);
        verify(channel, never()).sendMessage(anyString());

        future2.completeExceptionally(new RuntimeException("missing access"));

        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(channel).sendMessage(captor.capture());
        verify(sendAction).queue();

        String message = captor.getValue();
        assertTrue(message.contains("failed to re-add [Duplicate]"));
        assertFalse(message.contains("unable to reassign any"));
    }

    private static GuildMemberJoinEvent mockJoinEvent(long guildId, long userId) {
        GuildMemberJoinEvent event = mock(GuildMemberJoinEvent.class);
        Guild guild = mock(Guild.class);
        User user = mock(User.class);
        when(event.getGuild()).thenReturn(guild);
        when(event.getUser()).thenReturn(user);
        when(guild.getIdLong()).thenReturn(guildId);
        when(user.getIdLong()).thenReturn(userId);
        return event;
    }

    private static void invokeExecuteCommand(MemeKickCommand command, CommandEvent event) throws Exception {
        Method method = MemeKickCommand.class.getDeclaredMethod("executeCommand", CommandEvent.class);
        method.setAccessible(true);
        method.invoke(command, event);
    }

    private static class Fixture {
        final EventWaiter waiter = mock(EventWaiter.class);
        final MemeKickCommand command = mock(MemeKickCommand.class, CALLS_REAL_METHODS);
        final CommandEvent event = mock(CommandEvent.class);
        final Message message = mock(Message.class);
        final Mentions mentions = mock(Mentions.class);
        final Guild guild = mock(Guild.class);
        final TextChannel textChannel = mock(TextChannel.class);
        final Member caller = mock(Member.class);
        final Member selfMember = mock(Member.class);
        final SelfUser selfUser = mock(SelfUser.class);
        final User author = mock(User.class);
        final User targetUser = mock(User.class);
        final Member target = mock(Member.class);

        Fixture() throws Exception {
            Field waiterField = MemeKickCommand.class.getDeclaredField("waiter");
            waiterField.setAccessible(true);
            waiterField.set(command, waiter);

            when(event.isFromType(ChannelType.TEXT)).thenReturn(true);
            when(event.getMessage()).thenReturn(message);
            when(message.getMentions()).thenReturn(mentions);
            when(mentions.getUsers()).thenReturn(Collections.singletonList(targetUser));
            when(event.getSelfUser()).thenReturn(selfUser);
            when(event.getAuthor()).thenReturn(author);
            when(author.getName()).thenReturn("Caller");
            when(event.getGuild()).thenReturn(guild);
            when(guild.getIdLong()).thenReturn(GUILD_ID);
            when(event.getTextChannel()).thenReturn(textChannel);
            when(event.getMember()).thenReturn(caller);
            when(event.getSelfMember()).thenReturn(selfMember);

            when(targetUser.isBot()).thenReturn(false);
            when(targetUser.getIdLong()).thenReturn(TARGET_USER_ID);
            when(targetUser.getEffectiveName()).thenReturn("Target");
            when(guild.getMember(targetUser)).thenReturn(target);
            when(target.isOwner()).thenReturn(false);
            when(target.getEffectiveName()).thenReturn("Target");
            when(target.getRoles()).thenReturn(Collections.emptyList());
            when(caller.canInteract(target)).thenReturn(true);
            when(selfMember.canInteract(target)).thenReturn(true);
        }
    }
}
