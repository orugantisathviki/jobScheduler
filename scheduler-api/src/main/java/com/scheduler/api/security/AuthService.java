package com.scheduler.api.security;

import com.scheduler.api.dto.LoginRequest;
import com.scheduler.api.dto.LoginResponse;
import com.scheduler.api.dto.RegisterRequest;
import com.scheduler.api.dto.RegisterResponse;
import com.scheduler.api.exception.DuplicateEmailException;
import com.scheduler.api.exception.InvalidCredentialsException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Handles public user registration (always assigning {@link UserRole#ROLE_USER}) and
 * credential verification with constant-message, timing-equalized failure handling.
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final Clock clock;
    private final String dummyBcryptHash;

    public AuthService(
            UserRepository userRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            Clock clock
    ) {
        this.userRepository = Objects.requireNonNull(userRepository, "userRepository must not be null");
        this.passwordEncoder = Objects.requireNonNull(passwordEncoder, "passwordEncoder must not be null");
        this.jwtService = Objects.requireNonNull(jwtService, "jwtService must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.dummyBcryptHash = passwordEncoder.encode("DummyTimingEqualization1");
    }

    public RegisterResponse register(RegisterRequest request) {
        String normalizedEmail = PasswordPolicy.normalizeEmail(request.email());
        PasswordPolicy.validatePasswordStrength(request.password(), "Password");

        if (userRepository.existsByEmailIgnoreCase(normalizedEmail)) {
            throw new DuplicateEmailException(normalizedEmail);
        }

        Instant now = clock.instant();
        // Public registration always assigns ROLE_USER regardless of caller intent.
        UserAccount newUser = new UserAccount(
                UUID.randomUUID(),
                normalizedEmail,
                passwordEncoder.encode(request.password()),
                UserRole.ROLE_USER,
                true,
                now,
                now
        );
        UserAccount saved = userRepository.createUser(newUser);
        log.info("Registered user userId={} role={}", saved.id(), saved.role());
        return new RegisterResponse(saved.id(), saved.email(), saved.role(), saved.createdAt());
    }

    public LoginResponse login(LoginRequest request) {
        String normalizedEmail = PasswordPolicy.normalizeEmail(request.email());
        UserAccount user = userRepository.findByEmailIgnoreCase(normalizedEmail).orElse(null);
        if (user == null) {
            passwordEncoder.matches(request.password(), dummyBcryptHash);
            throw new InvalidCredentialsException();
        }
        if (!user.enabled() || !passwordEncoder.matches(request.password(), user.passwordHash())) {
            throw new InvalidCredentialsException();
        }

        AuthenticatedUser principal = new AuthenticatedUser(user.id(), user.email(), user.role());
        JwtService.IssuedToken issued = jwtService.issueToken(principal);
        log.info("User authenticated userId={} role={}", user.id(), user.role());
        return new LoginResponse(
                issued.token(),
                "Bearer",
                issued.expiresInSeconds(),
                issued.expiresAt(),
                user.id(),
                user.email(),
                user.role()
        );
    }
}
