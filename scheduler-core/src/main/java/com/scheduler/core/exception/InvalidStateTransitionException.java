package com.scheduler.core.exception;

import com.scheduler.core.model.JobId;
import com.scheduler.core.model.JobStatus;

/**
 * Thrown when an operation attempts an illegal lifecycle transition for a job.
 */
public class InvalidStateTransitionException extends RuntimeException {

    private final JobId jobId;
    private final JobStatus fromStatus;
    private final JobStatus toStatus;

    public InvalidStateTransitionException(JobId jobId, JobStatus fromStatus, JobStatus toStatus) {
        super("Illegal state transition for job %s: %s -> %s".formatted(jobId, fromStatus, toStatus));
        this.jobId = jobId;
        this.fromStatus = fromStatus;
        this.toStatus = toStatus;
    }

    public JobId getJobId() {
        return jobId;
    }

    public JobStatus getFromStatus() {
        return fromStatus;
    }

    public JobStatus getToStatus() {
        return toStatus;
    }
}
