package com.scheduler.api.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Explicit environment-based {@link UserRole#ROLE_ADMIN} bootstrapper.
 * <p>
 * Only activates when {@code SCHEDULER_BOOTSTRAP_ADMIN_EMAIL} is set, validates password
 * complexity, never creates a default hardcoded admin, never promotes an existing
 * non-admin account, and never logs credentials.
 */
@Component
public class AdminBootstrapRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AdminBootstrapRunner.class);

    private final SecurityProperties securityProperties;
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final Clock clock;

    public AdminBootstrapRunner(
            SecurityProperties securityProperties,
            UserRepository userRepository,
            PasswordEncoder passwordEncoder,
            Clock clock
    ) {
        this.securityProperties = securityProperties;
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.clock = clock;
    }

    @Override
    public void run(ApplicationArguments args) {
        SecurityProperties.BootstrapAdminProperties adminProps = securityProperties.getBootstrapAdmin();
        if (adminProps.getEmail() == null || adminProps.getEmail().isBlank()) {
            return;
        }

        String normalizedEmail = PasswordPolicy.normalizeEmail(adminProps.getEmail());
        String rawPassword = adminProps.getPassword();
        if (rawPassword == null || rawPassword.isBlank()) {
            throw new IllegalStateException(
                    "SCHEDULER_BOOTSTRAP_ADMIN_PASSWORD must be provided when SCHEDULER_BOOTSTRAP_ADMIN_EMAIL is configured");
        }
        try {
            PasswordPolicy.validatePasswordStrength(rawPassword, "Bootstrap admin password");
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(ex.getMessage());
        }

        Optional<UserAccount> existing = userRepository.findByEmailIgnoreCase(normalizedEmail);
        if (existing.isPresent()) {
            UserAccount account = existing.get();
            if (account.role() != UserRole.ROLE_ADMIN) {
                log.warn("Bootstrap admin skipped because existing account {} does not have ROLE_ADMIN; automatic promotion is disabled",
                        account.id());
            } else {
                log.info("Bootstrap admin account already provisioned userId={}", account.id());
            }
            return;
        }

        Instant now = clock.instant();
        UserAccount admin = new UserAccount(
                UUID.randomUUID(),
                normalizedEmail,
                passwordEncoder.encode(rawPassword),
                UserRole.ROLE_ADMIN,
                true,
                now,
                now
        );
        userRepository.createUser(admin);
        log.info("Provisioned bootstrap administrator account userId={}", admin.id());
    }
}
