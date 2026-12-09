package com.scheduler.core.execution;

import com.scheduler.core.model.JobId;
import com.scheduler.core.model.JobStatus;
import com.scheduler.core.model.RetryDecision;

import java.time.Instant;
import java.util.Objects;

/**
 * Immutable summary of a single job execution attempt on a worker thread.
 */
public record JobExecutionResult(
        JobId jobId,
        int attemptNumber,
        String workerId,
        JobStatus finalAttemptStatus,
        Instant startedAt,
        Instant finishedAt,
        boolean timedOut,
        String errorMessage,
        RetryDecision retryDecision,
        Instant nextRetryAt
) {
    public JobExecutionResult {
        Objects.requireNonNull(jobId, "jobId must not be null");
        if (attemptNumber < 1) {
            throw new IllegalArgumentException("attemptNumber must be >= 1");
        }
        Objects.requireNonNull(workerId, "workerId must not be null");
        Objects.requireNonNull(finalAttemptStatus, "finalAttemptStatus must not be null");
        Objects.requireNonNull(startedAt, "startedAt must not be null");
        Objects.requireNonNull(finishedAt, "finishedAt must not be null");
        Objects.requireNonNull(retryDecision, "retryDecision must not be null");
    }

    public JobExecutionResult(
            JobId jobId,
            String workerId,
            JobStatus finalAttemptStatus,
            Instant startedAt,
            Instant finishedAt,
            String errorMessage
    ) {
        this(jobId, 1, workerId, finalAttemptStatus, startedAt, finishedAt, false,
                errorMessage, RetryDecision.NOT_APPLICABLE, null);
    }
}
