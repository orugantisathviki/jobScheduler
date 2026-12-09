package com.scheduler.core.dependency;

/**
 * Defines how downstream dependent jobs are handled when an upstream prerequisite fails.
 */
public enum DependencyFailurePolicy {
    /**
     * Fail-fast: transitively mark waiting/created downstream jobs as {@code FAILED}
     * because their prerequisites can no longer complete automatically.
     */
    FAIL_CASCADE,

    /**
     * Transitive cancellation: mark waiting/created/ready downstream jobs as {@code CANCELLED}.
     */
    CANCEL_CASCADE,

    /**
     * Leave downstream jobs in {@code WAITING} so an operator can manually retry the failed
     * prerequisite and allow the workflow to resume later.
     */
    KEEP_WAITING
}
