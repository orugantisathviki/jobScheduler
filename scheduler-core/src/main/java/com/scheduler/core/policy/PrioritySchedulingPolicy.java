package com.scheduler.core.policy;

import com.scheduler.core.model.Job;

import java.time.Instant;
import java.util.Comparator;
import java.util.Objects;

/**
 * Strict priority scheduling policy.
 * <p>
 * Orders jobs by highest numerical {@code priority} first ({@code 10} before {@code 1}),
 * breaking ties by {@code submittedAt} (FCFS) and then {@code JobId}.
 */
public final class PrioritySchedulingPolicy implements SchedulingPolicy {

    private static final Comparator<Job> COMPARATOR = Comparator
            .comparingInt(Job::getPriority).reversed()
            .thenComparing(Job::getSubmittedAt)
            .thenComparing(job -> job.getId().value());

    @Override
    public SchedulingPolicyType type() {
        return SchedulingPolicyType.PRIORITY;
    }

    @Override
    public Comparator<Job> comparator(Instant referenceTime) {
        Objects.requireNonNull(referenceTime, "referenceTime must not be null");
        return COMPARATOR;
    }
}
