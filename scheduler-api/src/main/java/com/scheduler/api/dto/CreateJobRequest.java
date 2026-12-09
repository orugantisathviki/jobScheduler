package com.scheduler.api.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

/**
 * Request payload for creating and submitting a background job.
 */
public record CreateJobRequest(
        @NotBlank(message = "name must not be blank")
        @Size(max = 120, message = "name must not exceed 120 characters")
        String name,

        @NotBlank(message = "jobType must not be blank")
        @Size(max = 80, message = "jobType must not exceed 80 characters")
        String jobType,

        String payload,

        @Min(value = 1, message = "priority must be between 1 and 10")
        @Max(value = 10, message = "priority must be between 1 and 10")
        Integer priority,

        @Min(value = 0, message = "estimatedDurationMs must be >= 0")
        Long estimatedDurationMs,

        Instant scheduledAt,

        Instant deadline,

        Set<UUID> dependencyIds,

        @Min(value = 0, message = "maxRetries must be >= 0")
        Integer maxRetries,

        @Positive(message = "timeoutMs must be > 0")
        Long timeoutMs
) {
}
