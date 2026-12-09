package com.scheduler.core.execution;

import com.scheduler.core.model.JobId;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Execution context passed to a {@link JobHandler} during a single attempt.
 * <p>
 * Provides job metadata and cooperative cancellation hooks so long-running handlers
 * can abort cleanly when cancelled.
 */
public final class JobExecutionContext {

    private final JobId jobId;
    private final String jobName;
    private final String jobType;
    private final String payload;
    private final int attemptNumber;
    private final AtomicBoolean cancellationRequested;

    public JobExecutionContext(
            JobId jobId,
            String jobName,
            String jobType,
            String payload,
            int attemptNumber,
            AtomicBoolean cancellationRequested
    ) {
        this.jobId = Objects.requireNonNull(jobId, "jobId must not be null");
        this.jobName = Objects.requireNonNull(jobName, "jobName must not be null");
        this.jobType = Objects.requireNonNull(jobType, "jobType must not be null");
        this.payload = payload == null ? "" : payload;
        if (attemptNumber < 1) {
            throw new IllegalArgumentException("attemptNumber must be >= 1");
        }
        this.attemptNumber = attemptNumber;
        this.cancellationRequested = Objects.requireNonNull(cancellationRequested, "cancellationRequested must not be null");
    }

    public JobId jobId() {
        return jobId;
    }

    public String jobName() {
        return jobName;
    }

    public String jobType() {
        return jobType;
    }

    public String payload() {
        return payload;
    }

    public int attemptNumber() {
        return attemptNumber;
    }

    /**
     * Returns {@code true} if cancellation has been requested or the worker thread was interrupted.
     */
    public boolean isCancellationRequested() {
        return cancellationRequested.get() || Thread.currentThread().isInterrupted();
    }

    /**
     * Throws {@link InterruptedException} if cancellation has been requested for this execution.
     */
    public void throwIfCancelled() throws InterruptedException {
        if (isCancellationRequested()) {
            throw new InterruptedException("Job %s execution cancelled".formatted(jobId));
        }
    }
}
