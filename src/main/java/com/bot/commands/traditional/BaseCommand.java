package com.bot.commands.traditional;

import com.bot.db.GuildDAO;
import com.bot.db.MembershipDAO;
import com.bot.db.UserDAO;
import com.bot.exceptions.ForbiddenCommandException;
import com.bot.exceptions.PermsOutOfSyncException;
import com.bot.exceptions.UserExposableException;
import com.bot.exceptions.newstyle.UserVisibleException;
import com.bot.i18n.Translator;
import com.bot.metrics.MetricsManager;
import com.bot.tasks.CommandTaskExecutor;
import com.bot.utils.CommandPermissions;
import com.bot.utils.Logger;
import com.bot.utils.ScheduledCommandUtils;
import com.jagrosh.jdautilities.command.Command;
import com.jagrosh.jdautilities.command.CommandEvent;
import datadog.trace.api.Trace;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import org.slf4j.MDC;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public abstract class BaseCommand extends Command {
    private static final AtomicInteger CLEANUP_THREAD_COUNTER = new AtomicInteger(1);
    private static final ScheduledExecutorService SHARED_CLEANUP_SCHEDULER =
            Executors.newScheduledThreadPool(2, runnable -> {
                Thread thread = new Thread(runnable, "command-cleanup-" + CLEANUP_THREAD_COUNTER.getAndIncrement());
                thread.setDaemon(true);
                return thread;
            });

    protected MetricsManager metricsManager;
    protected Logger logger;
    protected MembershipDAO membershipDAO;
    protected GuildDAO guildDAO;
    protected UserDAO userDAO;
    protected ExecutorService commandExecutors;
    protected  ExecutorService scheduledCommandExecutor;
    protected ScheduledExecutorService commandCleanupScheduler;
    protected long scheduledCommandTimeoutMs = 20_000L;
    protected long scheduledCommandMaxQueueWaitMs = 20_000L;
    protected Translator.BotTranslator translator;

    public boolean canSchedule;

    public BaseCommand() {
        this.metricsManager = MetricsManager.Companion.getInstance();
        this.logger = new Logger(this.getClass().getSimpleName());
        this.membershipDAO = MembershipDAO.getInstance();
        this.guildDAO = GuildDAO.getInstance();
        this.userDAO = UserDAO.getInstance();
        this.commandExecutors = CommandTaskExecutor.getTaskExecutor();
        this.scheduledCommandExecutor = CommandTaskExecutor.getScheduledCommandExecutor();
        this.commandCleanupScheduler = SHARED_CLEANUP_SCHEDULER;
        translator = Translator.Companion.getInstance();
    }

    @Override
    @Trace(operationName = "pre-execute", resourceName = "baseCommand")
    protected void execute(CommandEvent commandEvent) {
        boolean scheduled = ScheduledCommandUtils.isScheduled(commandEvent);
        Guild guild = null;
        if (!commandEvent.isFromType(ChannelType.PRIVATE))
            guild = commandEvent.getGuild();

        metricsManager.markCommand(this.name, this.category.getName(), commandEvent.getAuthor(), guild, scheduled, false);
        if (!scheduled) {
            commandEvent.getChannel().sendTyping().queue();
            membershipDAO.addUserToGuild(commandEvent.getMember().getUser(), commandEvent.getGuild());
        }

        // Check the permissions to do the command
        try {
            if (!CommandPermissions.canExecuteCommand(this, commandEvent))
                return;
        } catch (ForbiddenCommandException e) {
            commandEvent.replyWarning(e.getMessage());
            return;
        } catch (PermsOutOfSyncException e) {
            commandEvent.replyError("Could not find the role required for " + this.category.getName() + " commands. Please have a mod set a new role");
            Logger logger = new Logger(this.getClass().getName());
            logger.warning(e.getMessage() + " " + commandEvent.getGuild().getId());
            return;
        } catch (Exception e) {
            commandEvent.replyError("Something went wrong with permissions, please try again or go checkout the support server and report the bug.");
            e.printStackTrace();
            Logger logger = new Logger(this.getClass().getName());
            logger.severe("Failed to get perms for " + this.getClass().getName(), e);
            return;
        }

        // Update last command used timestamp for eventual stale guild purge
        if (!scheduled && guild != null) {
            guildDAO.updateLastCommandRanTime(guild.getId());
            userDAO.updateLastCommandRanTime(commandEvent.getAuthor().getId());
        }

        // Add some details to the MDC on the thread before executing
        ExecutorService executorService = scheduled ? scheduledCommandExecutor : commandExecutors;
        final long submittedAtMs = System.currentTimeMillis();
        try {
            executorService.submit(() -> {
                if (scheduled && scheduledCommandMaxQueueWaitMs > 0) {
                    long waitedMs = System.currentTimeMillis() - submittedAtMs;
                    if (waitedMs > scheduledCommandMaxQueueWaitMs) {
                        logger.warning("Dropping stale scheduled command '" + this.name + "' after waiting " + waitedMs + "ms in queue");
                        return;
                    }
                }
                ScheduledFuture<?> timeoutTask = null;
                if (scheduled && commandCleanupScheduler != null && scheduledCommandTimeoutMs > 0) {
                    Thread workerThread = Thread.currentThread();
                    timeoutTask = commandCleanupScheduler.schedule(
                            workerThread::interrupt,
                            scheduledCommandTimeoutMs,
                            TimeUnit.MILLISECONDS
                    );
                }
                // Add some details to the MDC on the thread before executing
                try (MDC.MDCCloseable commandCloseable = MDC.putCloseable("command", this.name);
                     MDC.MDCCloseable argsCloseable = MDC.putCloseable("args", commandEvent.getArgs())){
                    executeCommand(commandEvent);
                } catch (Exception e) {
                    if (e instanceof UserExposableException) {
                        commandEvent.replyWarning(e.getMessage());
                        return;
                    }
                    // New style
                    if (e instanceof UserVisibleException) {
                        commandEvent.replyWarning(translator.translate(e.getMessage(), commandEvent.getGuild().getLocale().getLocale()));
                        return;
                    }
                    logger.severe("Exception Executing command", e);
                    commandEvent.replyError("Something went wrong executing that command. If this continues please contact the support server.");
                } finally {
                    if (timeoutTask != null) {
                        timeoutTask.cancel(false);
                    }
                    // Clear any stray interrupt flag before returning the worker thread to the pool
                    Thread.interrupted();
                }
            });
        } catch (RejectedExecutionException e) {
            logger.warning("Dropped command '" + this.name + "' because executor queue is full", e);
        }
    }

    protected abstract void executeCommand(CommandEvent commandEvent);
}
