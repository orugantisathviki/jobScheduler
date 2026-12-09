package com.scheduler.core.execution;

import com.scheduler.core.model.JobId;

import java.time.Instant;

/**
 * Immutable monitoring snapshot of a single worker slot inside {@link WorkerPool}.
 */
public record WorkerSnapshot(
        String workerId,
        WorkerState state,
        JobId currentJobId,
        Instant busySince,
        long completedCount,
        long failedCount,
        long cancelledCount
) {
}
