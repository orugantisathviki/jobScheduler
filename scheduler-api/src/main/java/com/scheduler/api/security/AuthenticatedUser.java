package com.scheduler.api.security;

import java.util.UUID;

/**
 * Authenticated principal extracted from verified JWT claims and attached to the security context.
 */
public record AuthenticatedUser(
        UUID userId,
        String email,
        UserRole role
) {
    public boolean isAdmin() {
        return role == UserRole.ROLE_ADMIN;
    }
}
