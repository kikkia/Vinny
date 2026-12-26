package commands;

import com.bot.commands.traditional.BaseCommand;
import com.bot.metrics.MetricsManager;
import com.bot.tasks.CommandTaskExecutor;
import com.bot.utils.CommandPermissions;
import com.bot.utils.ConstantStrings;
import com.bot.utils.Logger;
import com.jagrosh.jdautilities.command.Command;
import com.jagrosh.jdautilities.command.CommandEvent;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import org.junit.Test;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

public class BaseCommandTimeoutTest {

    private static class TestScheduledCommand extends BaseCommand {
        private final Runnable action;

        TestScheduledCommand(Runnable action) {
            super();
            this.name = "test-sched";
            this.category = new Command.Category("Test");
            this.action = action;
        }

        @Override
        protected void executeCommand(CommandEvent commandEvent) {
            action.run();
        }
    }

    private static CommandEvent mockScheduledEvent() {
        CommandEvent event = mock(CommandEvent.class);
        Message message = mock(Message.class);
        User author = mock(User.class);
        Guild guild = mock(Guild.class);
        Member member = mock(Member.class);

        when(event.getMessage()).thenReturn(message);
        when(message.getNonce()).thenReturn(ConstantStrings.SCHEDULED_FLAG);
        when(event.isFromType(ChannelType.PRIVATE)).thenReturn(false);
        when(event.getGuild()).thenReturn(guild);
        when(event.getAuthor()).thenReturn(author);
        when(event.getMember()).thenReturn(member);
        when(event.getArgs()).thenReturn("");
        return event;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = BaseCommand.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static void invokeExecute(BaseCommand command, CommandEvent event) throws Exception {
        Method execute = BaseCommand.class.getDeclaredMethod("execute", CommandEvent.class);
        execute.setAccessible(true);
        execute.invoke(command, event);
    }

    @Test
    public void testScheduledCommandTimeoutStartsOnExecutionNotSubmit() throws Exception {
        ExecutorService singleWorker = Executors.newSingleThreadExecutor();
        ScheduledExecutorService cleanup = Executors.newSingleThreadScheduledExecutor();
        try (MockedConstruction<Logger> ignored = mockConstruction(Logger.class);
             MockedStatic<CommandPermissions> perms = mockStatic(CommandPermissions.class)) {
            perms.when(() -> CommandPermissions.canExecuteCommand(any(Command.class), any(CommandEvent.class)))
                    .thenReturn(true);
            MetricsManager metrics = mock(MetricsManager.class);
            CountDownLatch fastCompleted = new CountDownLatch(1);
            AtomicBoolean wasInterrupted = new AtomicBoolean(false);

            TestScheduledCommand cmd = new TestScheduledCommand(() -> {
                wasInterrupted.set(Thread.currentThread().isInterrupted());
                fastCompleted.countDown();
            });
            setField(cmd, "metricsManager", metrics);
            setField(cmd, "scheduledCommandExecutor", singleWorker);
            setField(cmd, "commandCleanupScheduler", cleanup);
            setField(cmd, "scheduledCommandTimeoutMs", 150L);

            // Occupy the single worker thread longer than scheduledCommandTimeoutMs
            singleWorker.submit(() -> {
                try {
                    Thread.sleep(300L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });

            invokeExecute(cmd, mockScheduledEvent());

            assertTrue("Queued scheduled command should complete after filler finishes",
                    fastCompleted.await(2, TimeUnit.SECONDS));
            assertFalse("Queued scheduled command should not be timed out while waiting in queue",
                    wasInterrupted.get());
        } finally {
            singleWorker.shutdownNow();
            cleanup.shutdownNow();
        }
    }

    @Test
    public void testHungScheduledCommandIsInterruptedAndPoolThreadFlagCleared() throws Exception {
        ExecutorService singleWorker = Executors.newSingleThreadExecutor();
        ScheduledExecutorService cleanup = Executors.newSingleThreadScheduledExecutor();
        try (MockedConstruction<Logger> ignored = mockConstruction(Logger.class);
             MockedStatic<CommandPermissions> perms = mockStatic(CommandPermissions.class)) {
            perms.when(() -> CommandPermissions.canExecuteCommand(any(Command.class), any(CommandEvent.class)))
                    .thenReturn(true);
            MetricsManager metrics = mock(MetricsManager.class);
            CountDownLatch interrupted = new CountDownLatch(1);
            CountDownLatch nextRan = new CountDownLatch(1);
            AtomicBoolean nextSawInterruptFlag = new AtomicBoolean(true);

            TestScheduledCommand cmd = new TestScheduledCommand(() -> {
                try {
                    Thread.sleep(5_000L);
                } catch (InterruptedException e) {
                    interrupted.countDown();
                    Thread.currentThread().interrupt();
                }
            });
            setField(cmd, "metricsManager", metrics);
            setField(cmd, "scheduledCommandExecutor", singleWorker);
            setField(cmd, "commandCleanupScheduler", cleanup);
            setField(cmd, "scheduledCommandTimeoutMs", 100L);

            invokeExecute(cmd, mockScheduledEvent());

            assertTrue("Hung scheduled command should be interrupted",
                    interrupted.await(2, TimeUnit.SECONDS));

            // Subsequent task on the same pool thread must see a cleared interrupt flag
            singleWorker.submit(() -> {
                nextSawInterruptFlag.set(Thread.currentThread().isInterrupted());
                nextRan.countDown();
            });
            assertTrue("Follow-up task should run on worker pool", nextRan.await(2, TimeUnit.SECONDS));
            assertFalse("Worker thread interrupt flag must be cleared in finally", nextSawInterruptFlag.get());
        } finally {
            singleWorker.shutdownNow();
            cleanup.shutdownNow();
        }
    }

    @Test
    public void testStaleQueuedScheduledCommandIsDroppedBeforeExecuting() throws Exception {
        ExecutorService singleWorker = Executors.newSingleThreadExecutor();
        ScheduledExecutorService cleanup = Executors.newSingleThreadScheduledExecutor();
        try (MockedConstruction<Logger> ignored = mockConstruction(Logger.class);
             MockedStatic<CommandPermissions> perms = mockStatic(CommandPermissions.class)) {
            perms.when(() -> CommandPermissions.canExecuteCommand(any(Command.class), any(CommandEvent.class)))
                    .thenReturn(true);
            MetricsManager metrics = mock(MetricsManager.class);
            AtomicBoolean executed = new AtomicBoolean(false);
            CountDownLatch blockerStarted = new CountDownLatch(1);
            CountDownLatch releaseBlocker = new CountDownLatch(1);
            CountDownLatch sentinelDone = new CountDownLatch(1);

            TestScheduledCommand cmd = new TestScheduledCommand(() -> executed.set(true));
            setField(cmd, "metricsManager", metrics);
            setField(cmd, "scheduledCommandExecutor", singleWorker);
            setField(cmd, "commandCleanupScheduler", cleanup);
            setField(cmd, "scheduledCommandMaxQueueWaitMs", 100L);

            singleWorker.submit(() -> {
                blockerStarted.countDown();
                try {
                    releaseBlocker.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue("Blocker should start", blockerStarted.await(2, TimeUnit.SECONDS));

            // Queue scheduled command and sentinel while worker is guaranteed blocked
            invokeExecute(cmd, mockScheduledEvent());
            singleWorker.submit(sentinelDone::countDown);

            // Hold blocker longer than scheduledCommandMaxQueueWaitMs (100ms) after submit
            Thread.sleep(200L);
            releaseBlocker.countDown();

            assertTrue("Sentinel task should complete", sentinelDone.await(2, TimeUnit.SECONDS));
            assertFalse("Stale queued scheduled command must be dropped before executing", executed.get());
        } finally {
            singleWorker.shutdownNow();
            cleanup.shutdownNow();
        }
    }

    @Test
    public void testScheduledCommandExecutorBoundsQueueDropsExcessAndUsesDaemonThreads() throws Exception {
        ExecutorService pool = CommandTaskExecutor.createScheduledCommandExecutor(1, 2);
        try {
            CountDownLatch blockerStarted = new CountDownLatch(1);
            CountDownLatch releaseBlocker = new CountDownLatch(1);
            CountDownLatch allQueuedFinished = new CountDownLatch(3);
            AtomicBoolean isDaemon = new AtomicBoolean(false);
            AtomicInteger executedCount = new AtomicInteger(0);

            // Occupy the single worker thread
            pool.submit(() -> {
                isDaemon.set(Thread.currentThread().isDaemon());
                executedCount.incrementAndGet();
                blockerStarted.countDown();
                try {
                    releaseBlocker.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                allQueuedFinished.countDown();
            });
            assertTrue("Blocker should start", blockerStarted.await(2, TimeUnit.SECONDS));
            assertTrue("Scheduled command worker thread must be daemon", isDaemon.get());

            // Submit 2 queued tasks (fit in capacity=2) + 5 overflow tasks (dropped without blocking/throwing)
            for (int i = 0; i < 7; i++) {
                pool.submit(() -> {
                    executedCount.incrementAndGet();
                    allQueuedFinished.countDown();
                });
            }

            releaseBlocker.countDown();
            assertTrue("Active + 2 queued tasks should complete", allQueuedFinished.await(2, TimeUnit.SECONDS));
            // Give any stray task a brief chance if dropping failed
            Thread.sleep(100L);
            assertEquals("Only active + 2 queued tasks should run (5 dropped)", 3, executedCount.get());
        } finally {
            pool.shutdownNow();
        }
    }
}
