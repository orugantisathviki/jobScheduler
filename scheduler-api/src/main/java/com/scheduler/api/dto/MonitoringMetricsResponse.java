package com.scheduler.api.dto;

import com.scheduler.core.policy.SchedulingPolicyType;

import java.time.Instant;

/**
 * Detailed scheduler telemetry DTO cleanly separating cumulative counters/timers
 * from point-in-time queue and worker gauges.
 */
public record MonitoringMetricsResponse(
        Instant capturedAt,
        SchedulingPolicyType activePolicy,
        CumulativeMetrics cumulative,
        CurrentStateMetrics current
) {
    public record CumulativeMetrics(
            long submittedJobs,
            long completedJobs,
            long failedJobs,
            long cancelledJobs,
            long retriedJobs,
            long timedOutJobs,
            long executionAttemptsRecorded,
            double averageExecutionDurationMs,
            double maxExecutionDurationMs,
            long queueWaitSamplesRecorded,
            double averageQueueWaitDurationMs,
            double maxQueueWaitDurationMs
    ) {
    }

    public record CurrentStateMetrics(
            int readyQueueSize,
            int waitingQueueSize,
            int activeWorkers,
            int availableWorkers,
            int totalWorkers,
            double workerUtilization
    ) {
    }
}
