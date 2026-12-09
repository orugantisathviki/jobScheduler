package com.scheduler.api.dto;

import jakarta.validation.constraints.Size;

/**
 * Optional request body when cancelling or manually retrying a job.
 */
public record JobActionRequest(
        @Size(max = 250, message = "reason must not exceed 250 characters")
        String reason
) {
}
