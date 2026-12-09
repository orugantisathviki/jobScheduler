package com.scheduler.api.dto;

import com.scheduler.core.execution.WorkerSnapshot;
import com.scheduler.core.execution.WorkerState;

import java.time.Instant;
import java.util.UUID;

/**
 * External API representation of a worker slot's live status.
 */
public record WorkerSnapshotResponse(
        String workerId,
        WorkerState state,
        UUID currentJobId,
        Instant busySince,
        long completedCount,
        long failedCount,
        long cancelledCount
) {
    public static WorkerSnapshotResponse from(WorkerSnapshot snapshot) {
        return new WorkerSnapshotResponse(
                snapshot.workerId(),
                snapshot.state(),
                snapshot.currentJobId() != null ? snapshot.currentJobId().value() : null,
                snapshot.busySince(),
                snapshot.completedCount(),
                snapshot.failedCount(),
                snapshot.cancelledCount()
        );
    }
}
