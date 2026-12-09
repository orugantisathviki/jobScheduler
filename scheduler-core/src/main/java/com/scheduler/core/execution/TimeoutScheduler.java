package com.scheduler.core.execution;

import java.time.Duration;

/**
 * Abstraction for scheduling execution timeout callbacks, enabling deterministic
 * manual control in unit tests and real timer execution in production.
 */
@FunctionalInterface
public interface TimeoutScheduler extends AutoCloseable {

    ScheduledTimeout schedule(Duration delay, Runnable onTimeout);

    @Override
    default void close() {
    }

    /**
     * Handle for cancelling a pending timeout callback when an execution finishes early.
     */
    @FunctionalInterface
    interface ScheduledTimeout {
        void cancel();
    }
}
