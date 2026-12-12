package com.scheduler.api.security;

import com.scheduler.api.exception.DuplicateEmailException;
import com.scheduler.api.persistence.entity.UserEntity;
import com.scheduler.api.persistence.jpa.UserJpaRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

/**
 * PostgreSQL / JPA-backed {@link UserRepository}.
 */
@Repository
@Primary
@ConditionalOnProperty(name = "scheduler.persistence.enabled", havingValue = "true", matchIfMissing = true)
public class PostgresUserRepository implements UserRepository {

    private final UserJpaRepository userJpaRepository;

    public PostgresUserRepository(UserJpaRepository userJpaRepository) {
        this.userJpaRepository = userJpaRepository;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<UserAccount> findById(UUID id) {
        return userJpaRepository.findById(id).map(PostgresUserRepository::toDomain);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<UserAccount> findByEmailIgnoreCase(String normalizedEmail) {
        return userJpaRepository.findByEmailIgnoreCase(normalizedEmail).map(PostgresUserRepository::toDomain);
    }

    @Override
    @Transactional(readOnly = true)
    public boolean existsByEmailIgnoreCase(String normalizedEmail) {
        return userJpaRepository.existsByEmailIgnoreCase(normalizedEmail);
    }

    @Override
    @Transactional
    public UserAccount createUser(UserAccount user) {
        UserEntity entity = new UserEntity();
        entity.setId(user.id());
        entity.setEmail(user.email());
        entity.setPasswordHash(user.passwordHash());
        entity.setRole(user.role());
        entity.setEnabled(user.enabled());
        entity.setCreatedAt(user.createdAt());
        entity.setUpdatedAt(user.updatedAt());
        try {
            UserEntity saved = userJpaRepository.saveAndFlush(entity);
            return toDomain(saved);
        } catch (DataIntegrityViolationException ex) {
            throw new DuplicateEmailException(user.email());
        }
    }

    private static UserAccount toDomain(UserEntity e) {
        return new UserAccount(
                e.getId(),
                e.getEmail(),
                e.getPasswordHash(),
                e.getRole(),
                e.isEnabled(),
                e.getCreatedAt(),
                e.getUpdatedAt()
        );
    }
}
