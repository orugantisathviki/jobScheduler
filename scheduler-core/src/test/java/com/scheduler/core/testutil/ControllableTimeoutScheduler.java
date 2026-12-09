package com.scheduler.core.testutil;

import com.scheduler.core.execution.TimeoutScheduler;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Deterministic {@link TimeoutScheduler} allowing tests to inspect and manually trigger
 * scheduled timeout callbacks without relying on wall-clock timers or {@code Thread.sleep}.
 */
public final class ControllableTimeoutScheduler implements TimeoutScheduler {

    public static final class ScheduledTask {
        private final Duration delay;
        private final Runnable callback;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicBoolean fired = new AtomicBoolean(false);

        private ScheduledTask(Duration delay, Runnable callback) {
            this.delay = delay;
            this.callback = callback;
        }

        public Duration delay() {
            return delay;
        }

        public boolean isCancelled() {
            return cancelled.get();
        }

        public boolean isFired() {
            return fired.get();
        }

        public void fireIfActive() {
            if (!cancelled.get() && fired.compareAndSet(false, true)) {
                callback.run();
            }
        }

        /**
         * Invokes the underlying callback directly even if already cancelled, useful for
         * testing timeout-vs-completion race conditions.
         */
        public void forceFire() {
            fired.set(true);
            callback.run();
        }
    }

    private final List<ScheduledTask> tasks = new CopyOnWriteArrayList<>();

    @Override
    public ScheduledTimeout schedule(Duration delay, Runnable onTimeout) {
        ScheduledTask task = new ScheduledTask(delay, onTimeout);
        tasks.add(task);
        return () -> task.cancelled.set(true);
    }

    public List<ScheduledTask> allTasks() {
        return List.copyOf(tasks);
    }

    public ScheduledTask latestTask() {
        if (tasks.isEmpty()) {
            throw new IllegalStateException("No timeout tasks scheduled");
        }
        return tasks.getLast();
    }

    public int scheduledCount() {
        return tasks.size();
    }

    public void fireAllActive() {
        for (ScheduledTask task : tasks) {
            task.fireIfActive();
        }
    }
}
