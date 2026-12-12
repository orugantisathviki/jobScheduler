package com.scheduler.api.security;

import java.time.Instant;
import java.util.UUID;

/**
 * Immutable domain projection of a persisted user account (never returned directly in API responses).
 */
public record UserAccount(
        UUID id,
        String email,
        String passwordHash,
        UserRole role,
        boolean enabled,
        Instant createdAt,
        Instant updatedAt
) {
}
