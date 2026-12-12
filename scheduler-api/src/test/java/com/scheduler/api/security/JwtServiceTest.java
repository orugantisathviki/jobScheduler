package com.scheduler.api.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtServiceTest {

    private static final String STRONG_SECRET = "unit-test-strong-secret-key-with-more-than-32-bytes";
    private static final Instant T0 = Instant.parse("2026-01-01T10:00:00Z");

    @Test
    void failFastWhenSecretIsMissingWeakOrTooShort() {
        ObjectMapper mapper = new ObjectMapper();
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);

        SecurityProperties blank = new SecurityProperties();
        assertThatThrownBy(() -> new JwtService(blank, mapper, clock))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("missing");

        SecurityProperties weak = new SecurityProperties();
        weak.getJwt().setSecret("secret");
        assertThatThrownBy(() -> new JwtService(weak, mapper, clock))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("insecure");

        SecurityProperties shortSecret = new SecurityProperties();
        shortSecret.getJwt().setSecret("too-short-secret");
        assertThatThrownBy(() -> new JwtService(shortSecret, mapper, clock))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("32 bytes");
    }

    @Test
    void issuesAndVerifiesValidTokenWhileRejectingExpiredAndTamperedTokens() {
        AtomicReference<Instant> current = new AtomicReference<>(T0);
        Clock mutableClock = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return current.get();
            }
        };

        SecurityProperties props = new SecurityProperties();
        props.getJwt().setSecret(STRONG_SECRET);
        props.getJwt().setExpirationMs(60_000L);
        props.getJwt().setIssuer("scheduler-test");

        JwtService jwtService = new JwtService(props, new ObjectMapper(), mutableClock);
        AuthenticatedUser alice = new AuthenticatedUser(UUID.randomUUID(), "alice@example.com", UserRole.ROLE_USER);

        JwtService.IssuedToken issued = jwtService.issueToken(alice);
        AuthenticatedUser parsed = jwtService.verifyAndParse(issued.token());
        assertThat(parsed).isEqualTo(alice);

        // Tampered signature must fail
        String[] parts = issued.token().split("\\.");
        char last = parts[2].charAt(parts[2].length() - 1);
        String tamperedSig = parts[2].substring(0, parts[2].length() - 1) + (last == 'A' ? 'B' : 'A');
        assertThatThrownBy(() -> jwtService.verifyAndParse(parts[0] + "." + parts[1] + "." + tamperedSig))
                .isInstanceOf(JwtService.InvalidJwtException.class)
                .hasMessageContaining("signature");

        // Unsigned alg=none forgery must fail
        String noneHeader = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> jwtService.verifyAndParse(noneHeader + "." + parts[1] + "."))
                .isInstanceOf(JwtService.InvalidJwtException.class);

        // Advance past expiration -> expired token must fail
        current.set(T0.plus(Duration.ofSeconds(61)));
        assertThatThrownBy(() -> jwtService.verifyAndParse(issued.token()))
                .isInstanceOf(JwtService.InvalidJwtException.class)
                .hasMessageContaining("expired");
    }
}
