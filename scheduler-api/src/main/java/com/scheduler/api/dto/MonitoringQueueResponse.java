package com.scheduler.api.dto;

import com.scheduler.core.policy.SchedulingPolicyType;

import java.time.Instant;
import java.util.List;

/**
 * Live queue monitoring snapshot separating READY priority queue size and WAITING count.
 */
public record MonitoringQueueResponse(
        SchedulingPolicyType activePolicy,
        int readyQueueSize,
        int waitingQueueSize,
        Instant capturedAt,
        List<JobResponse> readyJobs
) {
}
