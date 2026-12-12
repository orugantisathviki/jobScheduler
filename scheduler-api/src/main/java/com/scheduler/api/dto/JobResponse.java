package com.scheduler.api.dto;

import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobId;
import com.scheduler.core.model.JobStatus;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * External API representation of a job snapshot.
 */
public record JobResponse(
        UUID id,
        UUID ownerId,
        String name,
        String jobType,
        String payload,
        JobStatus status,
        int priority,
        long estimatedDurationMs,
        Instant submittedAt,
        Instant scheduledAt,
        Instant deadline,
        Instant startedAt,
        Instant completedAt,
        int retryCount,
        int maxRetries,
        long timeoutMs,
        List<UUID> dependencyIds,
        String lastError
) {
    public static JobResponse from(Job job) {
        return from(job, null);
    }

    public static JobResponse from(Job job, UUID ownerId) {
        Job.JobSnapshot snap = job.snapshot();
        return new JobResponse(
                snap.id().value(),
                ownerId,
                snap.name(),
                snap.jobType(),
                job.getPayload(),
                snap.status(),
                snap.priority(),
                snap.estimatedDuration().toMillis(),
                snap.submittedAt(),
                snap.scheduledAt(),
                snap.deadline(),
                snap.startedAt(),
                snap.completedAt(),
                snap.retryCount(),
                snap.maxRetries(),
                job.getTimeout().toMillis(),
                job.getDependencyIds().stream().map(JobId::value).toList(),
                snap.lastError()
        );
    }
}
