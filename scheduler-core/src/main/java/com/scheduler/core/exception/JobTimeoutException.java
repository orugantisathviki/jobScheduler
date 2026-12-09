package com.scheduler.core.exception;

import com.scheduler.core.model.JobId;

import java.time.Duration;

/**
 * Exception representing an execution attempt that exceeded the job's configured timeout.
 */
public class JobTimeoutException extends RuntimeException {

    private final JobId jobId;
    private final Duration timeout;

    public JobTimeoutException(JobId jobId, Duration timeout) {
        super("Job %s execution timed out after %s".formatted(jobId, timeout));
        this.jobId = jobId;
        this.timeout = timeout;
    }

    public JobId getJobId() {
        return jobId;
    }

    public Duration getTimeout() {
        return timeout;
    }
}
