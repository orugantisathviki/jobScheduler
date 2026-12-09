package com.scheduler.core.retry;

/**
 * Classification of a job failure determining whether automatic retries may be attempted.
 */
public enum FailureCategory {
    RETRYABLE,
    NON_RETRYABLE
}
