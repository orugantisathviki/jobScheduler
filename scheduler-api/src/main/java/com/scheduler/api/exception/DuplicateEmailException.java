package com.scheduler.api.exception;

/**
 * Raised when attempting to register an email address that already exists.
 */
public class DuplicateEmailException extends RuntimeException {

    public DuplicateEmailException(String email) {
        super("An account with this email already exists");
    }
}
