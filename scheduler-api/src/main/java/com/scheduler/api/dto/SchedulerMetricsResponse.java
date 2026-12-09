package com.scheduler.api.dto;

import com.scheduler.core.policy.SchedulingPolicyType;

/**
 * Real-time scheduler telemetry computed from live job and worker state.
 */
public record SchedulerMetricsResponse(
        SchedulingPolicyType activePolicy,
        long totalJobs,
        long pendingJobs,
        long createdJobs,
        long waitingJobs,
        long readyJobs,
        long runningJobs,
        long completedJobs,
        long failedJobs,
        long cancelledJobs,
        double averageWaitingTimeMs,
        double throughputPerSecond,
        int totalWorkers,
        int activeWorkers,
        double workerUtilization
) {
}
