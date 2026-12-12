package com.scheduler.api.security;

/**
 * Application authorization roles enforced at API and service boundaries.
 */
public enum UserRole {
    ROLE_USER,
    ROLE_ADMIN;

    public String authority() {
        return name();
    }
}
