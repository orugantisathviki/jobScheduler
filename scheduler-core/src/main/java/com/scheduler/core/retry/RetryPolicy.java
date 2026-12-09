package com.scheduler.core.retry;

import com.scheduler.core.model.RetryDecision;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * Strategy deciding whether a failed execution attempt should be retried and when the next
 * attempt becomes eligible to run.
 */
public interface RetryPolicy {

    /**
     * Evaluates retry eligibility after a failed attempt.
     *
     * @param completedRetries number of retries already consumed prior to this failure (0 if initial attempt failed).
     * @param jobMaxRetries    per-job maximum retry limit configured on the {@code Job}.
     * @param failureCategory  classification of the failure.
     * @param failureTime      timestamp when the attempt failed.
     */
    RetryPlan evaluate(int completedRetries, int jobMaxRetries, FailureCategory failureCategory, Instant failureTime);

    /**
     * Returns a policy that never retries automatically.
     */
    static RetryPolicy noRetries() {
        return (completedRetries, jobMaxRetries, failureCategory, failureTime) -> {
            RetryDecision decision = failureCategory == FailureCategory.NON_RETRYABLE
                    ? RetryDecision.NON_RETRYABLE_ERROR
                    : RetryDecision.EXHAUSTED_RETRIES;
            return new RetryPlan(false, decision, Duration.ZERO, null);
        };
    }

    /**
     * Result of evaluating a retry policy.
     */
    record RetryPlan(
            boolean shouldRetry,
            RetryDecision decision,
            Duration delay,
            Instant nextRetryAt
    ) {
        public RetryPlan {
            Objects.requireNonNull(decision, "decision must not be null");
            Objects.requireNonNull(delay, "delay must not be null");
            if (shouldRetry && nextRetryAt == null) {
                throw new IllegalArgumentException("nextRetryAt must be present when shouldRetry is true");
            }
        }
    }
}
