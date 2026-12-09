package com.scheduler.core.model;

/**
 * Lifecycle states of an application-level background job.
 */
public enum JobStatus {
    /** Job has been instantiated and validated, not yet admitted to waiting or ready queues. */
    CREATED,
    /** Job is waiting for its scheduled execution time, dependencies, or retry backoff delay. */
    WAITING,
    /** Job is eligible for execution and sitting in the scheduler priority queue. */
    READY,
    /** Job has been claimed by a worker thread and is actively executing. */
    RUNNING,
    /** Job finished execution successfully. Terminal state. */
    COMPLETED,
    /** Job execution failed or was failed due to an upstream dependency failure. */
    FAILED,
    /** Job was explicitly cancelled before completion. Terminal state. */
    CANCELLED;

    /**
     * Returns {@code true} if no automatic progress is expected without external intervention,
     * and {@code true} strictly for terminal states ({@code COMPLETED}, {@code CANCELLED}).
     */
    public boolean isTerminal() {
        return this == COMPLETED || this == CANCELLED;
    }

    /**
     * Returns {@code true} if the job can still be cancelled.
     */
    public boolean isCancellable() {
        return !isTerminal();
    }
}
