package com.scheduler.api.security;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Shared email normalization and password policy enforcement across public registration
 * and environment-based administrator provisioning.
 */
public final class PasswordPolicy {

    public static final String PASSWORD_REGEX = "^(?=.*[a-z])(?=.*[A-Z])(?=.*\\d).+$";
    private static final Pattern PASSWORD_PATTERN = Pattern.compile(PASSWORD_REGEX);

    private PasswordPolicy() {
    }

    public static String normalizeEmail(String rawEmail) {
        if (rawEmail == null) {
            throw new IllegalArgumentException("Email must not be null");
        }
        String normalized = rawEmail.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("Email must not be blank");
        }
        return normalized;
    }

    public static void validatePasswordStrength(String password, String contextLabel) {
        if (password == null || password.length() < 8 || password.length() > 128
                || !PASSWORD_PATTERN.matcher(password).matches()) {
            throw new IllegalArgumentException(contextLabel
                    + " must be 8-128 characters and contain at least one lowercase letter, uppercase letter, and digit");
        }
    }
}
