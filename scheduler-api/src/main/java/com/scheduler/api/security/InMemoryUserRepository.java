package com.scheduler.api.security;

import com.scheduler.api.exception.DuplicateEmailException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;

import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Thread-safe in-memory {@link UserRepository} active only when {@code scheduler.persistence.enabled=false}.
 */
@Repository
@ConditionalOnProperty(name = "scheduler.persistence.enabled", havingValue = "false")
public class InMemoryUserRepository implements UserRepository {

    private final ConcurrentMap<UUID, UserAccount> byId = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, UUID> idByEmail = new ConcurrentHashMap<>();

    @Override
    public Optional<UserAccount> findById(UUID id) {
        return Optional.ofNullable(byId.get(id));
    }

    @Override
    public Optional<UserAccount> findByEmailIgnoreCase(String normalizedEmail) {
        UUID id = idByEmail.get(normalizedEmail.toLowerCase(Locale.ROOT));
        return id == null ? Optional.empty() : Optional.ofNullable(byId.get(id));
    }

    @Override
    public boolean existsByEmailIgnoreCase(String normalizedEmail) {
        return idByEmail.containsKey(normalizedEmail.toLowerCase(Locale.ROOT));
    }

    @Override
    public UserAccount createUser(UserAccount user) {
        String key = user.email().toLowerCase(Locale.ROOT);
        UUID existing = idByEmail.putIfAbsent(key, user.id());
        if (existing != null) {
            throw new DuplicateEmailException(user.email());
        }
        byId.put(user.id(), user);
        return user;
    }
}
