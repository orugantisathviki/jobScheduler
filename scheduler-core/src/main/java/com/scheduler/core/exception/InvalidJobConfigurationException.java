package com.scheduler.core.exception;

/**
 * Thrown when a job is constructed or modified with invalid configuration parameters
 * (for example, blank name, out-of-range priority, negative duration, or self-dependency).
 */
public class InvalidJobConfigurationException extends RuntimeException {

    public InvalidJobConfigurationException(String message) {
        super(message);
    }
}
