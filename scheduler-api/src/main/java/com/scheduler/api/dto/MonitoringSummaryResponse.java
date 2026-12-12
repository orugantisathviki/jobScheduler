package com.scheduler.api.dto;

import com.scheduler.core.policy.SchedulingPolicyType;

import java.time.Instant;

/**
 * Operational monitoring summary separating cumulative lifecycle totals from current runtime state.
 */
public record MonitoringSummaryResponse(
        Instant capturedAt,
        SchedulingPolicyType activePolicy,
        boolean engineRunning,
        CumulativeSummary cumulative,
        CurrentStateSummary current
) {
    public record CumulativeSummary(
            long submittedJobs,
            long completedJobs,
            long failedJobs,
            long cancelledJobs,
            long retriedJobs,
            long timedOutJobs
    ) {
    }

    public record CurrentStateSummary(
            int readyQueueSize,
            int waitingQueueSize,
            int activeWorkers,
            int availableWorkers,
            int totalWorkers,
            double workerUtilization
    ) {
    }
}
