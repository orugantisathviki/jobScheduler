package com.scheduler.api.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Login request payload.
 */
public record LoginRequest(
        @NotBlank(message = "Email must not be blank")
        @Email(message = "Email must be a valid email address")
        @Size(max = 320, message = "Email must be at most 320 characters")
        String email,

        @NotBlank(message = "Password must not be blank")
        @Size(max = 128, message = "Password length exceeds limit")
        String password
) {
    public LoginRequest {
        email = email != null ? email.trim() : null;
    }
}
