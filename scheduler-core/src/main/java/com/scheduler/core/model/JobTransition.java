package com.scheduler.core.model;

import java.time.Instant;
import java.util.Objects;

/**
 * Immutable audit record capturing a single state transition in a job's lifecycle.
 */
public record JobTransition(
        JobStatus fromStatus,
        JobStatus toStatus,
        Instant occurredAt,
        String reason
) {
    public JobTransition {
        Objects.requireNonNull(fromStatus, "fromStatus must not be null");
        Objects.requireNonNull(toStatus, "toStatus must not be null");
        Objects.requireNonNull(occurredAt, "occurredAt must not be null");
        reason = reason == null ? "" : reason;
    }
}
