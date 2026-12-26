package core;

import com.bot.Bot;
import com.bot.ShardingManager;
import com.bot.db.BannedImageDAO;
import com.bot.db.ChannelDAO;
import com.bot.db.GuildDAO;
import com.bot.db.MembershipDAO;
import com.bot.db.UserDAO;
import com.bot.metrics.MetricsManager;
import com.bot.models.InternalShard;
import com.bot.tasks.ResumeAudioTask;
import com.bot.utils.VinnyConfig;
import com.bot.voice.GuildVoiceProvider;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.events.guild.member.GuildMemberJoinEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.events.session.ShutdownEvent;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

public class BotLifecycleFixesTest {

    private static Bot newTestBot(ExecutorService executor,
                                  MembershipDAO membershipDAO,
                                  ShardingManager shardingManager) throws Exception {
        Constructor<Bot> ctor = Bot.class.getDeclaredConstructor(
                VinnyConfig.class,
                GuildDAO.class,
                MembershipDAO.class,
                ChannelDAO.class,
                BannedImageDAO.class,
                UserDAO.class,
                MetricsManager.class,
                ExecutorService.class,
                GuildVoiceProvider.class,
                ShardingManager.class
        );
        ctor.setAccessible(true);
        return ctor.newInstance(
                null,
                mock(GuildDAO.class),
                membershipDAO,
                mock(ChannelDAO.class),
                mock(BannedImageDAO.class),
                mock(UserDAO.class),
                mock(MetricsManager.class),
                executor,
                mock(GuildVoiceProvider.class),
                shardingManager
        );
    }

    private static boolean isExecutorShutdown(Bot bot) throws Exception {
        Method method = Bot.class.getDeclaredMethod("isExecutorShutdown");
        method.setAccessible(true);
        return (boolean) method.invoke(bot);
    }

    @Test
    public void testSingleShardShutdownDoesNotKillSharedExecutor() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        MembershipDAO membershipDAO = mock(MembershipDAO.class);
        Bot bot = newTestBot(executor, membershipDAO, null);

        try {
            ShutdownEvent shard0Shutdown = mock(ShutdownEvent.class);
            JDA shard0 = mock(JDA.class);
            when(shard0Shutdown.getJDA()).thenReturn(shard0);
            when(shard0.getShardInfo()).thenReturn(new JDA.ShardInfo(0, 2));

            bot.onShutdown(shard0Shutdown);

            assertFalse("Single shard shutdown must not shut down shared executor", isExecutorShutdown(bot));

            CountDownLatch joinExecuted = new CountDownLatch(1);
            GuildMemberJoinEvent shard1Join = mock(GuildMemberJoinEvent.class);
            User user = mock(User.class);
            Guild guild = mock(Guild.class);
            JDA shard1 = mock(JDA.class);
            when(shard1Join.getUser()).thenReturn(user);
            when(shard1Join.getGuild()).thenReturn(guild);
            when(shard1Join.getJDA()).thenReturn(shard1);
            when(shard1.getShardInfo()).thenReturn(new JDA.ShardInfo(1, 2));
            doAnswer(invocation -> {
                joinExecuted.countDown();
                return null;
            }).when(membershipDAO).addUserToGuild(user, guild);

            bot.onGuildMemberJoin(shard1Join);

            assertTrue("Shared executor must still execute tasks for other shards",
                    joinExecuted.await(5, TimeUnit.SECONDS));
            verify(membershipDAO).addUserToGuild(user, guild);

            bot.shutdown();
            assertTrue("Explicit bot.shutdown() must shut down executor", isExecutorShutdown(bot));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void testBotAndWebhookMessagesIgnoredInOnGuildMessageReceived() throws Exception {
        ExecutorService executor = mock(ExecutorService.class);
        Bot bot = newTestBot(executor, mock(MembershipDAO.class), null);

        MessageReceivedEvent botMessage = mock(MessageReceivedEvent.class);
        User botAuthor = mock(User.class);
        when(botMessage.getAuthor()).thenReturn(botAuthor);
        when(botAuthor.isBot()).thenReturn(true);
        when(botMessage.isWebhookMessage()).thenReturn(false);

        bot.onGuildMessageReceived(botMessage);

        MessageReceivedEvent webhookMessage = mock(MessageReceivedEvent.class);
        User humanAuthor = mock(User.class);
        when(webhookMessage.getAuthor()).thenReturn(humanAuthor);
        when(humanAuthor.isBot()).thenReturn(false);
        when(webhookMessage.isWebhookMessage()).thenReturn(true);

        bot.onGuildMessageReceived(webhookMessage);

        verifyNoInteractions(executor);
    }

    @Test
    public void testOnReadyUsesInjectedShardingManager() throws Exception {
        Field instanceField = ShardingManager.class.getDeclaredField("instance");
        instanceField.setAccessible(true);
        Object previousInstance = instanceField.get(null);
        instanceField.set(null, null);

        ExecutorService executor = mock(ExecutorService.class);
        ShardingManager injectedManager = mock(ShardingManager.class);
        Bot bot = newTestBot(executor, mock(MembershipDAO.class), injectedManager);

        try (MockedConstruction<ResumeAudioTask> ignored = mockConstruction(ResumeAudioTask.class)) {
            assertNull(ShardingManager.getInstance());

            ReadyEvent readyEvent = mock(ReadyEvent.class);
            JDA jda = mock(JDA.class);
            when(readyEvent.getJDA()).thenReturn(jda);
            when(jda.getShardInfo()).thenReturn(new JDA.ShardInfo(3, 4));

            bot.onReady(readyEvent);

            ArgumentCaptor<InternalShard> shardCaptor = ArgumentCaptor.forClass(InternalShard.class);
            verify(injectedManager).putShard(shardCaptor.capture());
            assertEquals(3, shardCaptor.getValue().getId());
            verify(executor).submit(any(Runnable.class));
        } finally {
            instanceField.set(null, previousInstance);
        }
    }

    @Test
    public void testShardingManagerInstanceFieldIsVolatile() throws Exception {
        Field instanceField = ShardingManager.class.getDeclaredField("instance");
        assertTrue("ShardingManager.instance must be volatile", Modifier.isVolatile(instanceField.getModifiers()));
    }
}
