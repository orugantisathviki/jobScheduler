package com.scheduler.core.exception;

/**
 * Marker runtime exception indicating a permanent job failure that must not be
 * automatically retried even if the job has remaining retry budget.
 */
public class NonRetryableJobException extends RuntimeException {

    public NonRetryableJobException(String message) {
        super(message);
    }

    public NonRetryableJobException(String message, Throwable cause) {
        super(message, cause);
    }
}
