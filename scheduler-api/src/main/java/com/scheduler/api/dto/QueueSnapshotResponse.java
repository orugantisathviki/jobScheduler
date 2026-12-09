package com.scheduler.api.dto;

import com.scheduler.core.policy.SchedulingPolicyType;

import java.time.Instant;
import java.util.List;

/**
 * Snapshot of the {@code READY} priority queue in scheduled execution order.
 */
public record QueueSnapshotResponse(
        SchedulingPolicyType activePolicy,
        int size,
        Instant capturedAt,
        List<JobResponse> jobs
) {
}
