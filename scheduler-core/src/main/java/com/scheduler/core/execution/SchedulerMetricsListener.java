package com.scheduler.core.execution;

import com.scheduler.core.model.Job;

import java.time.Duration;
import java.time.Instant;

/**
 * Framework-agnostic observer notified of verified scheduler lifecycle events.
 * <p>
 * Implementations reside outside {@code scheduler-core} (for example, binding events
 * to Micrometer counters and timers in {@code scheduler-api}) so the core engine remains
 * independent of observability libraries.
 */
public interface SchedulerMetricsListener {

    SchedulerMetricsListener NO_OP = new SchedulerMetricsListener() {
    };

    default void onJobSubmitted(Job job) {
    }

    default void onExecutionStarted(Job job, int attemptNumber, Duration queueWaitDuration) {
    }

    default void onAttemptFinished(JobExecutionResult result, Duration executionDuration) {
    }

    default void onJobCompleted(Job job, JobExecutionResult result) {
    }

    default void onJobFailed(Job job) {
    }

    default void onJobCancelled(Job job) {
    }

    default void onRetryScheduled(Job job, Instant nextRetryAt) {
    }

    default void onJobTimedOut(Job job, int attemptNumber) {
    }
}
