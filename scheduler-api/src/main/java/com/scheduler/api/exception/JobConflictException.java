package com.scheduler.api.exception;

/**
 * Thrown when an API operation conflicts with the job's current lifecycle state or dependencies.
 */
public class JobConflictException extends RuntimeException {

    public JobConflictException(String message) {
        super(message);
    }
}
