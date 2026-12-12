package com.scheduler.api.dto;

import com.scheduler.api.security.UserRole;

import java.time.Instant;
import java.util.UUID;

/**
 * Public response after successful account registration (omits password hash).
 */
public record RegisterResponse(
        UUID id,
        String email,
        UserRole role,
        Instant createdAt
) {
}
