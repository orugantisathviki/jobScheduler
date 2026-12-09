package com.scheduler.core.policy;

import com.scheduler.core.model.Job;

import java.time.Instant;
import java.util.Comparator;
import java.util.Objects;

/**
 * First Come, First Served (FCFS) scheduling policy.
 * <p>
 * Orders jobs strictly by earliest {@code submittedAt} timestamp, with {@code JobId}
 * as a deterministic tie-breaker.
 */
public final class FcfsSchedulingPolicy implements SchedulingPolicy {

    private static final Comparator<Job> COMPARATOR = Comparator
            .comparing(Job::getSubmittedAt)
            .thenComparing(job -> job.getId().value());

    @Override
    public SchedulingPolicyType type() {
        return SchedulingPolicyType.FCFS;
    }

    @Override
    public Comparator<Job> comparator(Instant referenceTime) {
        Objects.requireNonNull(referenceTime, "referenceTime must not be null");
        return COMPARATOR;
    }
}
