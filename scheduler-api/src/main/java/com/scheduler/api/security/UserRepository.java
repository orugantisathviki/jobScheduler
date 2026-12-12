package com.scheduler.api.security;

import java.util.Optional;
import java.util.UUID;

/**
 * Persistence boundary for user accounts across PostgreSQL and in-memory modes.
 */
public interface UserRepository {

    Optional<UserAccount> findById(UUID id);

    Optional<UserAccount> findByEmailIgnoreCase(String normalizedEmail);

    boolean existsByEmailIgnoreCase(String normalizedEmail);

    UserAccount createUser(UserAccount user);
}
