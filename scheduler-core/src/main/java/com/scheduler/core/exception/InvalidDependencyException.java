package com.scheduler.core.exception;

/**
 * Thrown when a job dependency graph operation is invalid (for example, referencing an
 * unknown prerequisite job, self-dependency, or linking against a terminal invalid job).
 */
public class InvalidDependencyException extends RuntimeException {

    public InvalidDependencyException(String message) {
        super(message);
    }
}
