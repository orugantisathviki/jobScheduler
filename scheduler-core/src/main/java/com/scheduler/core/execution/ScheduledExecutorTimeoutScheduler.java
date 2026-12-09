package com.scheduler.core.execution;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Production {@link TimeoutScheduler} backed by a dedicated daemon
 * {@link ScheduledExecutorService}.
 */
public final class ScheduledExecutorTimeoutScheduler implements TimeoutScheduler {

    private final ScheduledExecutorService executor;

    public ScheduledExecutorTimeoutScheduler() {
        this.executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "scheduler-timeout-monitor");
            thread.setDaemon(true);
            return thread;
        });
    }

    @Override
    public ScheduledTimeout schedule(Duration delay, Runnable onTimeout) {
        Objects.requireNonNull(delay, "delay must not be null");
        Objects.requireNonNull(onTimeout, "onTimeout must not be null");
        long nanos = Math.max(0L, delay.toNanos());
        ScheduledFuture<?> future = executor.schedule(onTimeout, nanos, TimeUnit.NANOSECONDS);
        return () -> future.cancel(false);
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
