package com.scheduler.api.dto;

import java.util.List;

/**
 * Aggregate view of worker pool capacity, utilization, and per-worker slots.
 */
public record WorkersOverviewResponse(
        int totalWorkers,
        int availableWorkers,
        int activeWorkers,
        double utilization,
        List<WorkerSnapshotResponse> workers
) {
}
