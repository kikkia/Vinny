package com.bot.tasks;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class CommandTaskExecutor {
    private static final Logger log = LoggerFactory.getLogger(CommandTaskExecutor.class);
    private static final int SCHEDULED_THREADS = 6;
    private static final int SCHEDULED_QUEUE_CAPACITY = 64;

    private static final ExecutorService taskExecutor = Executors.newCachedThreadPool();
    private static final ExecutorService scheduledCommandExecutor =
            createScheduledCommandExecutor(SCHEDULED_THREADS, SCHEDULED_QUEUE_CAPACITY);

    public static ExecutorService createScheduledCommandExecutor(int threads, int queueCapacity) {
        AtomicInteger counter = new AtomicInteger(1);
        ThreadFactory threadFactory = runnable -> {
            Thread thread = new Thread(runnable, "scheduled-command-worker-" + counter.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        };
        RejectedExecutionHandler dropAndWarn = (runnable, executor) ->
                log.warn("Dropped scheduled command task because queue is full (capacity={})", queueCapacity);
        return new ThreadPoolExecutor(
                threads,
                threads,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                threadFactory,
                dropAndWarn
        );
    }

    public static ExecutorService getTaskExecutor() {
        return taskExecutor;
    }

    public static ExecutorService getScheduledCommandExecutor() {
        return scheduledCommandExecutor;
    }
}
