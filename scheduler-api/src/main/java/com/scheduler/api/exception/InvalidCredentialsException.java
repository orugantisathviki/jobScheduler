package com.scheduler.api.exception;

/**
 * Raised on failed login without revealing whether an account exists for the supplied email.
 */
public class InvalidCredentialsException extends RuntimeException {

    public InvalidCredentialsException() {
        super("Invalid credentials");
    }
}
