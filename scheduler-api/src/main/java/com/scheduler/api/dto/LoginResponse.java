package com.scheduler.api.dto;

import com.scheduler.api.security.UserRole;

import java.time.Instant;
import java.util.UUID;

/**
 * Authenticated JWT login response DTO.
 */
public record LoginResponse(
        String accessToken,
        String tokenType,
        long expiresInSeconds,
        Instant expiresAt,
        UUID userId,
        String email,
        UserRole role
) {
}
