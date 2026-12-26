package com.bot.utils;

import club.minnced.discord.webhook.WebhookClient;
import club.minnced.discord.webhook.WebhookClientBuilder;
import com.bot.ShardingManager;
import com.bot.caching.WebhookClientCache;
import com.bot.db.ScheduledCommandDAO;
import com.bot.exceptions.ScheduledCommandFailedException;
import com.bot.metrics.MetricsManager;
import com.bot.models.ScheduledCommand;
import com.jagrosh.jdautilities.command.CommandEvent;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.*;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.internal.JDAImpl;
import net.dv8tion.jda.internal.entities.GuildImpl;
import net.dv8tion.jda.internal.entities.MemberImpl;
import net.dv8tion.jda.internal.entities.ReceivedMessage;
import net.dv8tion.jda.internal.entities.UserImpl;
import okhttp3.OkHttpClient;

import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static java.lang.Long.parseLong;

public class ScheduledCommandUtils {

    private static final OkHttpClient SHARED_WEBHOOK_HTTP_CLIENT = new OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build();

    private static final AtomicInteger WEBHOOK_THREAD_COUNTER = new AtomicInteger(1);
    private static final ScheduledExecutorService SHARED_WEBHOOK_SCHEDULER =
            Executors.newScheduledThreadPool(2, runnable -> {
                Thread thread = new Thread(runnable, "webhook-client-" + WEBHOOK_THREAD_COUNTER.getAndIncrement());
                thread.setDaemon(true);
                return thread;
            });
    private static final ScheduledExecutorService NON_CLOSING_WEBHOOK_SCHEDULER =
            new NonClosingScheduledExecutorService(SHARED_WEBHOOK_SCHEDULER);

    public static MetricsManager metricsManager;

    public static MessageReceivedEvent generateSimulatedMessageReceivedEvent(ScheduledCommand command, JDA shardJDA) {
        Message message = generateScheduledMessage(command, shardJDA);
        return new MessageReceivedEvent(shardJDA, 1, message);
    }

    private static Message generateScheduledMessage(ScheduledCommand command, JDA jda) {
        if (jda == null) {
            throw new IllegalStateException("JDA instance is null for scheduled command " + command.getId());
        }
        User user = new UserImpl(parseLong(command.getAuthor()), (JDAImpl) jda);
        Guild guild = jda.getGuildById(command.getGuild());
        if (guild == null) {
            throw new IllegalStateException("Guild " + command.getGuild() + " not found for scheduled command " + command.getId());
        }
        TextChannel channel = jda.getTextChannelById(command.getChannel());
        if (channel == null) {
            throw new IllegalStateException("TextChannel " + command.getChannel() + " not found in guild " + command.getGuild() + " for scheduled command " + command.getId());
        }
        return new ReceivedMessage(123,
                parseLong(command.getChannel()),
                parseLong(command.getGuild()),
                jda,
                guild,
                channel,
                MessageType.DEFAULT,
                null,
                false,
                0L,
                false,
                false,
                command.getCommand(),
                ConstantStrings.SCHEDULED_FLAG,
                user,
                new MemberImpl((GuildImpl) guild, user),
                null,
                null,
                null,
                null,
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                0,
                null,
                null,
                null,
                0);
    }

    public static JDA getShardForCommand(ScheduledCommand command) {
        ShardingManager shardingManager = ShardingManager.getInstance();
        return shardingManager.getShardForGuild(command.getGuild());
    }

    public static void deleteScheduledCommand(CommandEvent commandEvent, String content) {
        Logger logger = new Logger(ScheduledCommandUtils.class.getSimpleName());
        ScheduledCommandDAO scheduledCommandDAO = ScheduledCommandDAO.getInstance();

        int id;
        try {
            id = Integer.parseInt(content);
        } catch (Exception e) {
            commandEvent.replyWarning("That is not a valid id.");
            return;
        }

        VinnyConfig config = VinnyConfig.Companion.instance();

        try {
            ScheduledCommand scheduledCommand = scheduledCommandDAO.getScheduledCommandByID(id);
            boolean canDelete = scheduledCommand.getAuthor().equals(commandEvent.getAuthor().getId()) ||
                    scheduledCommand.getGuild().equals(commandEvent.getGuild().getId());
            // Allow owner to remove any scheduled command
            if (canDelete || commandEvent.getAuthor().getId().equals(config.getDiscordConfig().getOwnerId())) {
                scheduledCommandDAO.removeScheduledCommand(id);
                commandEvent.replySuccess("Successfully unscheduled command.");
            } else {
                commandEvent.replyWarning("You cannot operate on this command.");
            }
        } catch (SQLException e) {
            logger.severe("Failed to remove scheduled command", e);
            commandEvent.replyError("Something went wrong when removing the scheduled command.");
        } catch (NullPointerException e) {
            commandEvent.replyWarning("Cannot find the command ID");
        }
    }

    public static boolean canUseWebhook(TextChannel channel) {
        return channel != null && channel.getGuild().getSelfMember()
                .hasPermission(channel, Permission.VIEW_CHANNEL, Permission.MANAGE_WEBHOOKS);
    }

    public static boolean canDeliverToChannel(TextChannel channel) {
        return channel != null && (canUseWebhook(channel) || channel.canTalk());
    }

    public static WebhookClient getWebhookForChannel(CommandEvent commandEvent) throws ScheduledCommandFailedException {
        return getWebhookForChannel(commandEvent.getTextChannel());
    }

    public static WebhookClient getWebhookForChannel(TextChannel channel) throws ScheduledCommandFailedException {
        if (canUseWebhook(channel)) {

            WebhookClientCache clientCache = WebhookClientCache.getInstance();
            WebhookClient client = clientCache.get(channel.getId());
            if (client == null) {
                List<Webhook> hooks = channel.retrieveWebhooks().complete();

                // If there are webhooks with a usable token, lets send that way
                Optional<Webhook> vinnyHook = findReusableVinnyWebhook(hooks);
                if (!vinnyHook.isPresent()) {
                    vinnyHook = Optional.of(channel.createWebhook("vinny").complete());
                }
                client = buildSharedWebhookClient(vinnyHook.get().getUrl());
                clientCache.put(channel.getId(), client);
            }
            
            return client;
        } else {
            throw new ScheduledCommandFailedException(ConstantStrings.SCHEDULED_WEBHOOK_FAIL);
        }
    }

    public static WebhookClient buildSharedWebhookClient(String url) {
        return new WebhookClientBuilder(url)
                .setHttpClient(SHARED_WEBHOOK_HTTP_CLIENT)
                .setExecutorService(NON_CLOSING_WEBHOOK_SCHEDULER)
                .setDaemon(true)
                .build();
    }

    public static ScheduledExecutorService getSharedWebhookScheduler() {
        return SHARED_WEBHOOK_SCHEDULER;
    }

    public static Optional<Webhook> findReusableVinnyWebhook(List<Webhook> hooks) {
        return hooks.stream()
                .filter(webhook -> webhook.getName().equalsIgnoreCase("vinny")
                        && webhook.getToken() != null
                        && !webhook.getToken().isEmpty())
                .findFirst();
    }

    public static boolean isScheduled(CommandEvent event) {
        return Objects.equals(event.getMessage().getNonce(), ConstantStrings.SCHEDULED_FLAG);
    }

    private static final class NonClosingScheduledExecutorService implements ScheduledExecutorService {
        private final ScheduledExecutorService delegate;

        private NonClosingScheduledExecutorService(ScheduledExecutorService delegate) {
            this.delegate = delegate;
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            return delegate.schedule(command, delay, unit);
        }

        @Override
        public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit) {
            return delegate.schedule(callable, delay, unit);
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) {
            return delegate.scheduleAtFixedRate(command, initialDelay, period, unit);
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay, TimeUnit unit) {
            return delegate.scheduleWithFixedDelay(command, initialDelay, delay, unit);
        }

        @Override
        public void shutdown() {
            // No-op: shared pool must not be shut down when an individual WebhookClient closes.
        }

        @Override
        public List<Runnable> shutdownNow() {
            return Collections.emptyList();
        }

        @Override
        public boolean isShutdown() {
            return false;
        }

        @Override
        public boolean isTerminated() {
            return false;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return false;
        }

        @Override
        public void close() {
            // No-op: prevent Java 19+ ExecutorService.close() from spinning on awaitTermination().
        }

        @Override
        public <T> Future<T> submit(Callable<T> task) {
            return delegate.submit(task);
        }

        @Override
        public <T> Future<T> submit(Runnable task, T result) {
            return delegate.submit(task, result);
        }

        @Override
        public Future<?> submit(Runnable task) {
            return delegate.submit(task);
        }

        @Override
        public <T> List<Future<T>> invokeAll(Collection<? extends Callable<T>> tasks) throws InterruptedException {
            return delegate.invokeAll(tasks);
        }

        @Override
        public <T> List<Future<T>> invokeAll(Collection<? extends Callable<T>> tasks, long timeout, TimeUnit unit) throws InterruptedException {
            return delegate.invokeAll(tasks, timeout, unit);
        }

        @Override
        public <T> T invokeAny(Collection<? extends Callable<T>> tasks) throws InterruptedException, ExecutionException {
            return delegate.invokeAny(tasks);
        }

        @Override
        public <T> T invokeAny(Collection<? extends Callable<T>> tasks, long timeout, TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
            return delegate.invokeAny(tasks, timeout, unit);
        }

        @Override
        public void execute(Runnable command) {
            delegate.execute(command);
        }
    }
}
