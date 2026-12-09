package com.scheduler.core.policy;

import com.scheduler.core.model.Job;

import java.time.Instant;
import java.util.Comparator;

/**
 * Strategy interface for interchangeable job scheduling algorithms.
 * <p>
 * Implementations provide a deterministic {@link Comparator} evaluated at a fixed
 * {@code referenceTime} so priority-queue heap invariants are preserved during any
 * single enqueue, poll, or rebalance operation.
 */
public interface SchedulingPolicy {

    /**
     * Returns the identifier of this scheduling policy.
     */
    SchedulingPolicyType type();

    /**
     * Returns a comparator that orders higher-urgency (next-to-execute) jobs first
     * according to the given {@code referenceTime}.
     */
    Comparator<Job> comparator(Instant referenceTime);

    /**
     * Returns {@code true} if relative ordering between jobs can change as wall-clock
     * time advances (for example, due to aging or approaching deadlines).
     */
    default boolean isTimeDependent() {
        return false;
    }
}
