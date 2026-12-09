package com.scheduler.core.model;

import java.time.Instant;
import java.util.Objects;

/**
 * Immutable audit record for a single execution attempt of a {@link Job}.
 * <p>
 * Explicitly distinguishes initial execution ({@code attemptNumber == 1, retry == false})
 * from subsequent retry attempts ({@code attemptNumber > 1, retry == true}).
 */
public record JobExecutionAttempt(
        int attemptNumber,
        boolean retry,
        String workerId,
        Instant startedAt,
        Instant finishedAt,
        JobStatus outcomeStatus,
        boolean timedOut,
        boolean interrupted,
        String failureReason,
        RetryDecision retryDecision,
        Instant nextRetryAt
) {
    public JobExecutionAttempt {
        if (attemptNumber < 1) {
            throw new IllegalArgumentException("attemptNumber must be >= 1");
        }
        if (retry != (attemptNumber > 1)) {
            throw new IllegalArgumentException("retry flag must match (attemptNumber > 1)");
        }
        Objects.requireNonNull(workerId, "workerId must not be null");
        Objects.requireNonNull(startedAt, "startedAt must not be null");
        Objects.requireNonNull(finishedAt, "finishedAt must not be null");
        Objects.requireNonNull(outcomeStatus, "outcomeStatus must not be null");
        Objects.requireNonNull(retryDecision, "retryDecision must not be null");
        if (retryDecision == RetryDecision.SCHEDULED_RETRY && nextRetryAt == null) {
            throw new IllegalArgumentException("nextRetryAt must be provided when retryDecision is SCHEDULED_RETRY");
        }
        if (retryDecision != RetryDecision.SCHEDULED_RETRY && nextRetryAt != null) {
            throw new IllegalArgumentException("nextRetryAt must be null unless retryDecision is SCHEDULED_RETRY");
        }
    }

    public JobExecutionAttempt(
            int attemptNumber,
            boolean retry,
            String workerId,
            Instant startedAt,
            Instant finishedAt,
            JobStatus outcomeStatus,
            boolean timedOut,
            String failureReason,
            RetryDecision retryDecision,
            Instant nextRetryAt
    ) {
        this(attemptNumber, retry, workerId, startedAt, finishedAt, outcomeStatus, timedOut,
                false, failureReason, retryDecision, nextRetryAt);
    }
}
