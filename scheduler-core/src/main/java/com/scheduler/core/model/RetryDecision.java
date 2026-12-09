package com.scheduler.core.model;

/**
 * Outcome of retry evaluation after a job execution attempt concludes.
 */
public enum RetryDecision {
    /** Attempt succeeded or was cancelled; no retry evaluation applies. */
    NOT_APPLICABLE,
    /** Attempt failed with a retryable error and remaining budget; retry scheduled. */
    SCHEDULED_RETRY,
    /** Attempt failed, but maximum retry attempts were exhausted. */
    EXHAUSTED_RETRIES,
    /** Attempt failed with a non-retryable exception or policy disallowing retries. */
    NON_RETRYABLE_ERROR
}
