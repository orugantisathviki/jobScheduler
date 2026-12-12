package com.scheduler.api.security;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Stateless HS256 JWT issuer and verifier using JCA {@code HmacSHA256} and constant-time
 * signature comparison, with fail-fast startup validation of the configured signing secret.
 */
@Service
public class JwtService {

    private static final String ALGORITHM = "HmacSHA256";
    private static final int MIN_SECRET_BYTES = 32;
    private static final Set<String> DISALLOWED_SECRETS = Set.of(
            "secret",
            "changeme",
            "password",
            "jwt-secret",
            "default-secret",
            "change-this-secret"
    );
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };
    private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder URL_DECODER = Base64.getUrlDecoder();

    private final byte[] signingKeyBytes;
    private final long expirationMillis;
    private final String issuer;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public JwtService(SecurityProperties properties, ObjectMapper objectMapper, Clock clock) {
        Objects.requireNonNull(properties, "properties must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");

        SecurityProperties.JwtProperties jwt = properties.getJwt();
        String rawSecret = jwt.getSecret();
        if (rawSecret == null || rawSecret.isBlank()) {
            throw new IllegalStateException(
                    "JWT signing secret is missing; configure JWT_SECRET (minimum 32 bytes)");
        }
        String normalizedLower = rawSecret.trim().toLowerCase(Locale.ROOT);
        if (DISALLOWED_SECRETS.contains(normalizedLower)) {
            throw new IllegalStateException("JWT signing secret uses an insecure placeholder value");
        }
        byte[] keyBytes = rawSecret.getBytes(StandardCharsets.UTF_8);
        if (keyBytes.length < MIN_SECRET_BYTES) {
            throw new IllegalStateException(
                    "JWT signing secret must be at least " + MIN_SECRET_BYTES + " bytes for HS256");
        }
        if (jwt.getExpirationMs() <= 0) {
            throw new IllegalStateException("JWT expirationMs must be strictly positive");
        }
        if (jwt.getIssuer() == null || jwt.getIssuer().isBlank()) {
            throw new IllegalStateException("JWT issuer must not be blank");
        }

        this.signingKeyBytes = keyBytes;
        this.expirationMillis = jwt.getExpirationMs();
        this.issuer = jwt.getIssuer().trim();
    }

    public IssuedToken issueToken(AuthenticatedUser user) {
        Objects.requireNonNull(user, "user must not be null");
        Instant now = clock.instant();
        Instant expiresAt = now.plusMillis(expirationMillis);

        Map<String, Object> header = Map.of("alg", "HS256", "typ", "JWT");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sub", user.userId().toString());
        payload.put("email", user.email());
        payload.put("role", user.role().name());
        payload.put("iss", issuer);
        payload.put("iat", now.getEpochSecond());
        payload.put("exp", expiresAt.getEpochSecond());

        try {
            String encodedHeader = URL_ENCODER.encodeToString(objectMapper.writeValueAsBytes(header));
            String encodedPayload = URL_ENCODER.encodeToString(objectMapper.writeValueAsBytes(payload));
            String signingInput = encodedHeader + "." + encodedPayload;
            String signature = URL_ENCODER.encodeToString(computeHmac(signingInput));
            return new IssuedToken(signingInput + "." + signature, expiresAt, expirationMillis / 1000L);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to sign JWT token", ex);
        }
    }

    public AuthenticatedUser verifyAndParse(String token) {
        if (token == null || token.isBlank()) {
            throw new InvalidJwtException("Missing JWT token");
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3) {
            throw new InvalidJwtException("Malformed JWT structure");
        }

        String signingInput = parts[0] + "." + parts[1];
        byte[] suppliedSig;
        byte[] headerBytes;
        byte[] payloadBytes;
        try {
            suppliedSig = URL_DECODER.decode(parts[2]);
            headerBytes = URL_DECODER.decode(parts[0]);
            payloadBytes = URL_DECODER.decode(parts[1]);
        } catch (IllegalArgumentException ex) {
            throw new InvalidJwtException("Malformed base64url JWT encoding");
        }

        byte[] expectedSig = computeHmac(signingInput);
        if (!MessageDigest.isEqual(expectedSig, suppliedSig)) {
            throw new InvalidJwtException("Invalid JWT signature");
        }

        Map<String, Object> header;
        Map<String, Object> claims;
        try {
            header = objectMapper.readValue(headerBytes, MAP_TYPE);
            claims = objectMapper.readValue(payloadBytes, MAP_TYPE);
        } catch (Exception ex) {
            throw new InvalidJwtException("Unreadable JWT JSON claims");
        }

        if (!"HS256".equals(header.get("alg")) || !"JWT".equals(header.get("typ"))) {
            throw new InvalidJwtException("Unsupported JWT header algorithm or type");
        }
        if (!issuer.equals(claims.get("iss"))) {
            throw new InvalidJwtException("Invalid JWT issuer");
        }

        long expEpochSeconds = readRequiredLong(claims, "exp");
        long nowEpochSeconds = clock.instant().getEpochSecond();
        if (nowEpochSeconds >= expEpochSeconds) {
            throw new InvalidJwtException("JWT token has expired");
        }

        String sub = readRequiredString(claims, "sub");
        String email = readRequiredString(claims, "email");
        String rawRole = readRequiredString(claims, "role");
        try {
            return new AuthenticatedUser(UUID.fromString(sub), email, UserRole.valueOf(rawRole));
        } catch (IllegalArgumentException ex) {
            throw new InvalidJwtException("Invalid JWT identity or role claim");
        }
    }

    private byte[] computeHmac(String signingInput) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(signingKeyBytes, ALGORITHM));
            return mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }

    private static String readRequiredString(Map<String, Object> claims, String key) {
        Object val = claims.get(key);
        if (!(val instanceof String s) || s.isBlank()) {
            throw new InvalidJwtException("Missing JWT claim: " + key);
        }
        return s;
    }

    private static long readRequiredLong(Map<String, Object> claims, String key) {
        Object val = claims.get(key);
        if (val instanceof Number n) {
            return n.longValue();
        }
        throw new InvalidJwtException("Missing numeric JWT claim: " + key);
    }

    public record IssuedToken(String token, Instant expiresAt, long expiresInSeconds) {
    }

    public static final class InvalidJwtException extends RuntimeException {
        public InvalidJwtException(String message) {
            super(message);
        }
    }
}
