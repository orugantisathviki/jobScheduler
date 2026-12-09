package com.scheduler.api.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.time.Instant;

/**
 * Request payload for updating configuration of a pending ({@code CREATED}, {@code WAITING},
 * or {@code READY}) job.
 */
public record UpdateJobRequest(
        @NotBlank(message = "name must not be blank")
        @Size(max = 120, message = "name must not exceed 120 characters")
        String name,

        String payload,

        @NotNull(message = "priority must not be null")
        @Min(value = 1, message = "priority must be between 1 and 10")
        @Max(value = 10, message = "priority must be between 1 and 10")
        Integer priority,

        @NotNull(message = "estimatedDurationMs must not be null")
        @Min(value = 0, message = "estimatedDurationMs must be >= 0")
        Long estimatedDurationMs,

        Instant scheduledAt,

        Instant deadline,

        @NotNull(message = "maxRetries must not be null")
        @Min(value = 0, message = "maxRetries must be >= 0")
        Integer maxRetries,

        @NotNull(message = "timeoutMs must not be null")
        @Positive(message = "timeoutMs must be > 0")
        Long timeoutMs
) {
}
