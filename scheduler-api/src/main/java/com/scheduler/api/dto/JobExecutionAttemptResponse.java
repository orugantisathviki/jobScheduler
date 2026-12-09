package com.scheduler.api.dto;

import com.scheduler.core.model.JobExecutionAttempt;
import com.scheduler.core.model.JobStatus;
import com.scheduler.core.model.RetryDecision;

import java.time.Duration;
import java.time.Instant;

/**
 * External API representation of a single execution attempt record.
 */
public record JobExecutionAttemptResponse(
        int attemptNumber,
        boolean retry,
        String workerId,
        Instant startedAt,
        Instant finishedAt,
        long durationMs,
        JobStatus outcomeStatus,
        boolean timedOut,
        String failureReason,
        RetryDecision retryDecision,
        Instant nextRetryAt
) {
    public static JobExecutionAttemptResponse from(JobExecutionAttempt attempt) {
        long durationMs = Math.max(0L, Duration.between(attempt.startedAt(), attempt.finishedAt()).toMillis());
        return new JobExecutionAttemptResponse(
                attempt.attemptNumber(),
                attempt.retry(),
                attempt.workerId(),
                attempt.startedAt(),
                attempt.finishedAt(),
                durationMs,
                attempt.outcomeStatus(),
                attempt.timedOut(),
                attempt.failureReason(),
                attempt.retryDecision(),
                attempt.nextRetryAt()
        );
    }
}
