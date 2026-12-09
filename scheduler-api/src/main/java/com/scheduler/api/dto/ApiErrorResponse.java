package com.scheduler.api.dto;

import java.time.Instant;
import java.util.Map;

/**
 * Standardized error response payload returned by {@link com.scheduler.api.exception.GlobalExceptionHandler}.
 */
public record ApiErrorResponse(
        Instant timestamp,
        int status,
        String error,
        String message,
        String path,
        Map<String, String> fieldErrors
) {
    public static ApiErrorResponse of(int status, String error, String message, String path) {
        return new ApiErrorResponse(Instant.now(), status, error, message, path, Map.of());
    }
}
