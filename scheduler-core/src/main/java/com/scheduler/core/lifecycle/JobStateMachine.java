package com.scheduler.core.lifecycle;

import com.scheduler.core.exception.InvalidStateTransitionException;
import com.scheduler.core.model.JobId;
import com.scheduler.core.model.JobStatus;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Defines and validates legal lifecycle transitions for {@link com.scheduler.core.model.Job}.
 * <p>
 * Backed by an {@link EnumMap} and {@link EnumSet} for O(1) lookup with zero hashing overhead.
 */
public final class JobStateMachine {

    private static final Map<JobStatus, Set<JobStatus>> ALLOWED_TRANSITIONS;

    static {
        EnumMap<JobStatus, Set<JobStatus>> map = new EnumMap<>(JobStatus.class);
        map.put(JobStatus.CREATED, immutableSet(JobStatus.WAITING, JobStatus.READY, JobStatus.CANCELLED));
        map.put(JobStatus.WAITING, immutableSet(JobStatus.READY, JobStatus.FAILED, JobStatus.CANCELLED));
        map.put(JobStatus.READY, immutableSet(JobStatus.RUNNING, JobStatus.CANCELLED));
        map.put(JobStatus.RUNNING, immutableSet(JobStatus.COMPLETED, JobStatus.FAILED, JobStatus.WAITING, JobStatus.CANCELLED));
        map.put(JobStatus.FAILED, immutableSet(JobStatus.WAITING, JobStatus.READY, JobStatus.CANCELLED));
        map.put(JobStatus.COMPLETED, Collections.emptySet());
        map.put(JobStatus.CANCELLED, Collections.emptySet());
        ALLOWED_TRANSITIONS = Collections.unmodifiableMap(map);
    }

    private JobStateMachine() {
    }

    private static Set<JobStatus> immutableSet(JobStatus first, JobStatus... rest) {
        return Collections.unmodifiableSet(EnumSet.of(first, rest));
    }

    /**
     * Returns {@code true} if transitioning directly from {@code from} to {@code to} is permitted.
     */
    public static boolean isTransitionAllowed(JobStatus from, JobStatus to) {
        Objects.requireNonNull(from, "from status must not be null");
        Objects.requireNonNull(to, "to status must not be null");
        return ALLOWED_TRANSITIONS.getOrDefault(from, Collections.emptySet()).contains(to);
    }

    /**
     * Returns an unmodifiable set of legal target states from the given {@code from} state.
     */
    public static Set<JobStatus> allowedTargets(JobStatus from) {
        Objects.requireNonNull(from, "from status must not be null");
        return ALLOWED_TRANSITIONS.getOrDefault(from, Collections.emptySet());
    }

    /**
     * Validates that {@code from -> to} is legal for {@code jobId}, throwing
     * {@link InvalidStateTransitionException} if not.
     */
    public static void validateTransition(JobId jobId, JobStatus from, JobStatus to) {
        if (!isTransitionAllowed(from, to)) {
            throw new InvalidStateTransitionException(jobId, from, to);
        }
    }
}
