package com.scheduler.core.policy;

import com.scheduler.core.model.Job;

import java.time.Instant;
import java.util.Comparator;
import java.util.Objects;

/**
 * Shortest Job First (SJF) scheduling policy.
 * <p>
 * Orders jobs by smallest {@code estimatedDuration} first, breaking ties by
 * {@code submittedAt} (FCFS) and then {@code JobId}.
 */
public final class SjfSchedulingPolicy implements SchedulingPolicy {

    private static final Comparator<Job> COMPARATOR = Comparator
            .comparing(Job::getEstimatedDuration)
            .thenComparing(Job::getSubmittedAt)
            .thenComparing(job -> job.getId().value());

    @Override
    public SchedulingPolicyType type() {
        return SchedulingPolicyType.SJF;
    }

    @Override
    public Comparator<Job> comparator(Instant referenceTime) {
        Objects.requireNonNull(referenceTime, "referenceTime must not be null");
        return COMPARATOR;
    }
}
