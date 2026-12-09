package com.scheduler.api.exception;

import com.scheduler.core.model.JobId;

/**
 * Thrown when a requested job does not exist.
 */
public class JobNotFoundException extends RuntimeException {

    public JobNotFoundException(JobId jobId) {
        super("Job not found: " + jobId);
    }
}
