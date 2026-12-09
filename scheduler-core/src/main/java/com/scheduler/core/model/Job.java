package com.scheduler.core.model;

import com.scheduler.core.exception.InvalidJobConfigurationException;
import com.scheduler.core.exception.InvalidStateTransitionException;
import com.scheduler.core.lifecycle.JobStateMachine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Core domain entity representing a background job managed by the scheduling engine.
 * <p>
 * All mutable lifecycle state is encapsulated and guarded by an internal {@link ReentrantLock}
 * so concurrent scheduler, worker, and cancellation threads observe linearizable transitions
 * and consistent field snapshots.
 */
public final class Job {

    private static final Logger log = LoggerFactory.getLogger(Job.class);

    public static final int MIN_PRIORITY = 1;
    public static final int MAX_PRIORITY = 10;
    public static final int DEFAULT_PRIORITY = 5;
    public static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(5);

    private final JobId id;
    private String name;
    private final String jobType;
    private String payload;
    private int priority;
    private Duration estimatedDuration;
    private final Instant submittedAt;
    private Instant deadline;
    private final Set<JobId> dependencyIds;
    private int maxRetries;
    private Duration timeout;

    private final ReentrantLock lock = new ReentrantLock();
    private JobStatus status;
    private Instant scheduledAt;
    private Instant startedAt;
    private Instant completedAt;
    private int retryCount;
    private long executionSequence;
    private String lastError;
    private final List<JobTransition> transitions;
    private final List<JobExecutionAttempt> executionAttempts;

    private Job(Builder builder) {
        this.id = builder.id;
        this.name = builder.name;
        this.jobType = builder.jobType;
        this.payload = builder.payload;
        this.priority = builder.priority;
        this.estimatedDuration = builder.estimatedDuration;
        this.submittedAt = builder.submittedAt;
        this.scheduledAt = builder.scheduledAt;
        this.deadline = builder.deadline;
        this.dependencyIds = Collections.unmodifiableSet(new LinkedHashSet<>(builder.dependencyIds));
        this.maxRetries = builder.maxRetries;
        this.timeout = builder.timeout;
        this.status = JobStatus.CREATED;
        this.retryCount = 0;
        this.executionSequence = 0L;
        this.transitions = new ArrayList<>();
        this.executionAttempts = new ArrayList<>();
    }

    private Job(ReconstituteSpec spec) {
        this.id = spec.id();
        this.name = spec.name();
        this.jobType = spec.jobType();
        this.payload = spec.payload() == null ? "" : spec.payload();
        this.priority = spec.priority();
        this.estimatedDuration = spec.estimatedDuration();
        this.submittedAt = spec.submittedAt();
        this.scheduledAt = spec.scheduledAt();
        this.deadline = spec.deadline();
        this.dependencyIds = spec.dependencyIds() == null
                ? Collections.emptySet()
                : Collections.unmodifiableSet(new LinkedHashSet<>(spec.dependencyIds()));
        this.maxRetries = spec.maxRetries();
        this.timeout = spec.timeout();
        this.status = spec.status();
        this.startedAt = spec.startedAt();
        this.completedAt = spec.completedAt();
        this.retryCount = spec.retryCount();
        this.executionSequence = spec.executionSequence();
        this.lastError = spec.lastError();
        this.transitions = spec.transitions() == null ? new ArrayList<>() : new ArrayList<>(spec.transitions());
        this.executionAttempts = spec.executionAttempts() == null
                ? new ArrayList<>()
                : new ArrayList<>(spec.executionAttempts());
    }

    public static Builder builder(String name, String jobType) {
        return new Builder(name, jobType);
    }

    /**
     * Reconstitutes a persisted {@link Job} directly into its stored lifecycle state and
     * audit history without replaying {@code CREATED -> WAITING -> READY} transitions.
     */
    public static Job reconstitute(ReconstituteSpec spec) {
        Objects.requireNonNull(spec, "ReconstituteSpec must not be null");
        Objects.requireNonNull(spec.id(), "Job id must not be null");
        if (spec.jobType() == null || spec.jobType().isBlank()) {
            throw new InvalidJobConfigurationException("Job type must not be null or blank");
        }
        Objects.requireNonNull(spec.status(), "Job status must not be null");
        Objects.requireNonNull(spec.submittedAt(), "submittedAt must not be null");
        Objects.requireNonNull(spec.scheduledAt(), "scheduledAt must not be null");

        validateConfiguration(
                spec.name(),
                spec.priority(),
                spec.estimatedDuration(),
                spec.scheduledAt(),
                spec.deadline(),
                spec.maxRetries(),
                spec.timeout()
        );
        if (spec.retryCount() < 0) {
            throw new InvalidJobConfigurationException("retryCount must be >= 0");
        }
        if (spec.executionSequence() < 0) {
            throw new InvalidJobConfigurationException("executionSequence must be >= 0");
        }
        if (spec.dependencyIds() != null && spec.dependencyIds().contains(spec.id())) {
            throw new InvalidJobConfigurationException("A job cannot depend on itself: " + spec.id());
        }
        if ((spec.status() == JobStatus.COMPLETED || spec.status() == JobStatus.CANCELLED)
                && spec.completedAt() == null) {
            throw new InvalidJobConfigurationException(
                    "completedAt must not be null for terminal status " + spec.status());
        }
        if (spec.transitions() != null) {
            for (JobTransition transition : spec.transitions()) {
                Objects.requireNonNull(transition, "Transition history cannot contain null entries");
            }
        }
        if (spec.executionAttempts() != null) {
            for (JobExecutionAttempt attempt : spec.executionAttempts()) {
                Objects.requireNonNull(attempt, "Execution attempts cannot contain null entries");
            }
        }
        return new Job(spec);
    }

    /**
     * Moves a newly created job into {@link JobStatus#WAITING}.
     */
    public void submitToWait(Instant now, String reason) {
        Objects.requireNonNull(now, "now must not be null");
        lock.lock();
        try {
            transitionLocked(JobStatus.WAITING, now, reason);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Evaluates whether the job satisfies all readiness prerequisites at {@code now}:
     * <ul>
     *     <li>Current status is {@link JobStatus#CREATED} or {@link JobStatus#WAITING} (not cancelled or terminal).</li>
     *     <li>Scheduled execution time has arrived ({@code !now.isBefore(scheduledAt)}).</li>
     *     <li>All upstream dependencies have completed successfully.</li>
     * </ul>
     */
    public boolean isEligibleForReady(Instant now, boolean allDependenciesCompleted) {
        Objects.requireNonNull(now, "now must not be null");
        lock.lock();
        try {
            return isEligibleForReadyLocked(now, allDependenciesCompleted);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Atomically promotes the job to {@link JobStatus#READY} if and only if all readiness
     * conditions hold.
     *
     * @return {@code true} if the job transitioned to {@code READY}; {@code false} otherwise.
     */
    public boolean promoteToReady(Instant now, boolean allDependenciesCompleted, String reason) {
        Objects.requireNonNull(now, "now must not be null");
        lock.lock();
        try {
            if (!isEligibleForReadyLocked(now, allDependenciesCompleted)) {
                return false;
            }
            transitionLocked(JobStatus.READY, now, reason);
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Transitions the job from {@link JobStatus#READY} to {@link JobStatus#RUNNING}.
     *
     * @throws InvalidStateTransitionException if the job is not currently {@code READY}.
     */
    public void start(Instant now) {
        Objects.requireNonNull(now, "now must not be null");
        lock.lock();
        try {
            transitionLocked(JobStatus.RUNNING, now, "Claimed by worker");
            this.startedAt = now;
            this.completedAt = null;
            this.executionSequence++;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Atomically claims the job for execution if it is currently {@link JobStatus#READY}.
     * Prevents duplicate concurrent execution when multiple workers race on the same job.
     *
     * @return {@code true} if this caller won the claim and moved the job to {@code RUNNING}.
     */
    public boolean tryStart(Instant now) {
        Objects.requireNonNull(now, "now must not be null");
        lock.lock();
        try {
            if (this.status != JobStatus.READY) {
                return false;
            }
            transitionLocked(JobStatus.RUNNING, now, "Claimed by worker");
            this.startedAt = now;
            this.completedAt = null;
            this.executionSequence++;
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Marks a {@link JobStatus#RUNNING} job as {@link JobStatus#COMPLETED}.
     */
    public void complete(Instant now) {
        Objects.requireNonNull(now, "now must not be null");
        lock.lock();
        try {
            transitionLocked(JobStatus.COMPLETED, now, "Execution completed");
            this.completedAt = now;
            this.lastError = null;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Atomically completes the job and records the execution attempt only if it is still
     * {@link JobStatus#RUNNING} on {@code expectedSequence}. Prevents stale attempts from
     * overwriting newer attempts.
     */
    public boolean completeIfAttempt(long expectedSequence, Instant now, JobExecutionAttempt attempt) {
        Objects.requireNonNull(now, "now must not be null");
        Objects.requireNonNull(attempt, "attempt must not be null");
        lock.lock();
        try {
            if (this.executionSequence != expectedSequence || this.status != JobStatus.RUNNING) {
                return false;
            }
            transitionLocked(JobStatus.COMPLETED, now, "Execution completed");
            this.completedAt = now;
            this.lastError = null;
            this.executionAttempts.add(attempt);
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Marks the job as {@link JobStatus#FAILED} from {@link JobStatus#RUNNING} or {@link JobStatus#WAITING}
     * (for instance, when an upstream dependency fails).
     */
    public void fail(Instant now, String errorMessage) {
        Objects.requireNonNull(now, "now must not be null");
        lock.lock();
        try {
            String message = (errorMessage == null || errorMessage.isBlank())
                    ? "Execution failed"
                    : errorMessage;
            transitionLocked(JobStatus.FAILED, now, message);
            this.completedAt = now;
            this.lastError = message;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Atomically marks a {@link JobStatus#RUNNING} job as {@link JobStatus#FAILED} and records
     * the execution attempt only if {@code expectedSequence} matches the active attempt.
     */
    public boolean failIfAttempt(
            long expectedSequence,
            Instant now,
            String errorMessage,
            JobExecutionAttempt attempt
    ) {
        Objects.requireNonNull(now, "now must not be null");
        Objects.requireNonNull(attempt, "attempt must not be null");
        lock.lock();
        try {
            if (this.executionSequence != expectedSequence || this.status != JobStatus.RUNNING) {
                return false;
            }
            String message = (errorMessage == null || errorMessage.isBlank())
                    ? "Execution failed"
                    : errorMessage;
            transitionLocked(JobStatus.FAILED, now, message);
            this.completedAt = now;
            this.lastError = message;
            this.executionAttempts.add(attempt);
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Schedules an automatic retry after a running attempt fails, moving {@code RUNNING -> WAITING}
     * until {@code nextScheduledAt}.
     */
    public void scheduleAutomaticRetry(Instant nextScheduledAt, Instant now, String errorMessage) {
        Objects.requireNonNull(nextScheduledAt, "nextScheduledAt must not be null");
        Objects.requireNonNull(now, "now must not be null");
        lock.lock();
        try {
            if (this.status != JobStatus.RUNNING) {
                throw new InvalidStateTransitionException(this.id, this.status, JobStatus.WAITING);
            }
            if (this.retryCount >= this.maxRetries) {
                throw new InvalidJobConfigurationException(
                        "Cannot schedule automatic retry for job %s: retryCount (%d) reached maxRetries (%d)"
                                .formatted(this.id, this.retryCount, this.maxRetries));
            }
            this.retryCount++;
            this.scheduledAt = nextScheduledAt;
            this.lastError = errorMessage;
            transitionLocked(JobStatus.WAITING, now, "Scheduled retry #" + this.retryCount + ": " + errorMessage);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Atomically moves a {@link JobStatus#RUNNING} attempt to {@link JobStatus#WAITING} for retry
     * and records the attempt only if {@code expectedSequence} matches the active attempt.
     */
    public boolean scheduleAutomaticRetryIfAttempt(
            long expectedSequence,
            Instant nextScheduledAt,
            Instant now,
            String errorMessage,
            JobExecutionAttempt attempt
    ) {
        Objects.requireNonNull(nextScheduledAt, "nextScheduledAt must not be null");
        Objects.requireNonNull(now, "now must not be null");
        Objects.requireNonNull(attempt, "attempt must not be null");
        lock.lock();
        try {
            if (this.executionSequence != expectedSequence || this.status != JobStatus.RUNNING) {
                return false;
            }
            if (this.retryCount >= this.maxRetries) {
                return false;
            }
            this.retryCount++;
            this.scheduledAt = nextScheduledAt;
            this.lastError = errorMessage;
            transitionLocked(JobStatus.WAITING, now, "Scheduled retry #" + this.retryCount + ": " + errorMessage);
            this.executionAttempts.add(attempt);
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Atomically ensures a cancelled attempt is in {@link JobStatus#CANCELLED} and records
     * its {@link JobExecutionAttempt} once when {@code expectedSequence} matches.
     */
    public boolean recordCancelledAttemptIfMatches(
            long expectedSequence,
            Instant now,
            String reason,
            JobExecutionAttempt attempt
    ) {
        Objects.requireNonNull(now, "now must not be null");
        Objects.requireNonNull(attempt, "attempt must not be null");
        lock.lock();
        try {
            if (this.executionSequence != expectedSequence) {
                return false;
            }
            if (this.status == JobStatus.RUNNING) {
                transitionLocked(JobStatus.CANCELLED, now, reason == null || reason.isBlank() ? "Cancelled" : reason);
                this.completedAt = now;
            } else if (this.status != JobStatus.CANCELLED) {
                return false;
            }
            boolean alreadyRecorded = this.executionAttempts.stream()
                    .anyMatch(existing -> existing.attemptNumber() == attempt.attemptNumber());
            if (!alreadyRecorded) {
                this.executionAttempts.add(attempt);
            }
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Manually requeues a {@link JobStatus#FAILED} job for another execution attempt.
     */
    public void manualRetry(Instant now, boolean allDependenciesCompleted, String reason) {
        Objects.requireNonNull(now, "now must not be null");
        lock.lock();
        try {
            if (this.status != JobStatus.FAILED) {
                JobStatus attemptedTarget = allDependenciesCompleted ? JobStatus.READY : JobStatus.WAITING;
                throw new InvalidStateTransitionException(this.id, this.status, attemptedTarget);
            }
            this.retryCount++;
            this.completedAt = null;
            this.scheduledAt = now;
            JobStatus target = allDependenciesCompleted ? JobStatus.READY : JobStatus.WAITING;
            transitionLocked(target, now, reason == null || reason.isBlank() ? "Manual retry #" + this.retryCount : reason);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Cancels the job if it has not reached a terminal state.
     *
     * @throws InvalidStateTransitionException if already {@code COMPLETED} or {@code CANCELLED}.
     */
    public void cancel(Instant now, String reason) {
        Objects.requireNonNull(now, "now must not be null");
        lock.lock();
        try {
            transitionLocked(JobStatus.CANCELLED, now, reason == null || reason.isBlank() ? "Cancelled" : reason);
            this.completedAt = now;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Non-throwing cancellation helper.
     *
     * @return {@code true} if the job transitioned to {@code CANCELLED}; {@code false} if already terminal.
     */
    public boolean tryCancel(Instant now, String reason) {
        return tryCancelReturningPrevious(now, reason).isPresent();
    }

    /**
     * Atomically transitions a non-terminal job to {@link JobStatus#CANCELLED} and returns
     * the previous status, or {@link Optional#empty()} if already terminal.
     */
    public Optional<JobStatus> tryCancelReturningPrevious(Instant now, String reason) {
        Objects.requireNonNull(now, "now must not be null");
        lock.lock();
        try {
            if (!JobStateMachine.isTransitionAllowed(this.status, JobStatus.CANCELLED)) {
                return Optional.empty();
            }
            JobStatus previous = this.status;
            transitionLocked(JobStatus.CANCELLED, now, reason == null || reason.isBlank() ? "Cancelled" : reason);
            this.completedAt = now;
            return Optional.of(previous);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns whether automatic retry attempts remain based on {@code retryCount < maxRetries}.
     */
    public boolean canAutoRetry() {
        lock.lock();
        try {
            return retryCount < maxRetries;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Captures a consistent, immutable point-in-time snapshot of all mutable lifecycle fields.
     */
    public JobSnapshot snapshot() {
        lock.lock();
        try {
            return new JobSnapshot(
                    id,
                    name,
                    jobType,
                    status,
                    priority,
                    estimatedDuration,
                    submittedAt,
                    scheduledAt,
                    deadline,
                    startedAt,
                    completedAt,
                    retryCount,
                    maxRetries,
                    executionSequence,
                    lastError,
                    List.copyOf(transitions),
                    List.copyOf(executionAttempts)
            );
        } finally {
            lock.unlock();
        }
    }

    private boolean isEligibleForReadyLocked(Instant now, boolean allDependenciesCompleted) {
        if (this.status != JobStatus.CREATED && this.status != JobStatus.WAITING) {
            return false;
        }
        if (now.isBefore(this.scheduledAt)) {
            return false;
        }
        return allDependenciesCompleted;
    }

    /**
     * Updates mutable configuration fields of a pending job ({@code CREATED}, {@code WAITING},
     * or {@code READY}). Rejects modifications once the job is {@code RUNNING} or finished.
     * Changing {@code scheduledAt} is permitted only while {@code CREATED} or {@code WAITING}.
     */
    public void updatePendingConfiguration(
            String name,
            String payload,
            int priority,
            Duration estimatedDuration,
            Instant scheduledAt,
            Instant deadline,
            int maxRetries,
            Duration timeout
    ) {
        Objects.requireNonNull(scheduledAt, "scheduledAt must not be null");
        validateConfiguration(name, priority, estimatedDuration, scheduledAt, deadline, maxRetries, timeout);

        lock.lock();
        try {
            if (this.status != JobStatus.CREATED && this.status != JobStatus.WAITING && this.status != JobStatus.READY) {
                throw new InvalidStateTransitionException(this.id, this.status, this.status);
            }
            if (this.status == JobStatus.READY && !this.scheduledAt.equals(scheduledAt) && scheduledAt.isAfter(this.scheduledAt)) {
                throw new InvalidJobConfigurationException("Cannot defer scheduledAt once job is already READY");
            }
            this.name = name;
            this.payload = payload == null ? "" : payload;
            this.priority = priority;
            this.estimatedDuration = estimatedDuration;
            this.scheduledAt = scheduledAt;
            this.deadline = deadline;
            this.maxRetries = maxRetries;
            this.timeout = timeout;
        } finally {
            lock.unlock();
        }
    }

    private static void validateConfiguration(
            String name,
            int priority,
            Duration estimatedDuration,
            Instant scheduledAt,
            Instant deadline,
            int maxRetries,
            Duration timeout
    ) {
        if (name == null || name.isBlank()) {
            throw new InvalidJobConfigurationException("Job name must not be null or blank");
        }
        if (priority < MIN_PRIORITY || priority > MAX_PRIORITY) {
            throw new InvalidJobConfigurationException(
                    "Priority must be between %d and %d, got %d".formatted(MIN_PRIORITY, MAX_PRIORITY, priority));
        }
        if (estimatedDuration == null || estimatedDuration.isNegative()) {
            throw new InvalidJobConfigurationException("Estimated duration must be non-null and non-negative");
        }
        if (maxRetries < 0) {
            throw new InvalidJobConfigurationException("maxRetries must be >= 0, got " + maxRetries);
        }
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            throw new InvalidJobConfigurationException("Timeout must be strictly positive");
        }
        if (deadline != null && deadline.isBefore(scheduledAt)) {
            throw new InvalidJobConfigurationException("Deadline cannot be before scheduledAt");
        }
    }

    private void transitionLocked(JobStatus target, Instant now, String reason) {
        JobStateMachine.validateTransition(this.id, this.status, target);
        JobStatus previous = this.status;
        this.status = target;
        this.transitions.add(new JobTransition(previous, target, now, reason));
        log.debug("Job {} transitioned {} -> {} ({})", id, previous, target, reason);
    }

    public JobId getId() {
        return id;
    }

    public String getName() {
        lock.lock();
        try {
            return name;
        } finally {
            lock.unlock();
        }
    }

    public String getJobType() {
        return jobType;
    }

    public String getPayload() {
        lock.lock();
        try {
            return payload;
        } finally {
            lock.unlock();
        }
    }

    public int getPriority() {
        lock.lock();
        try {
            return priority;
        } finally {
            lock.unlock();
        }
    }

    public Duration getEstimatedDuration() {
        lock.lock();
        try {
            return estimatedDuration;
        } finally {
            lock.unlock();
        }
    }

    public Instant getSubmittedAt() {
        return submittedAt;
    }

    public Optional<Instant> getDeadline() {
        lock.lock();
        try {
            return Optional.ofNullable(deadline);
        } finally {
            lock.unlock();
        }
    }

    public Set<JobId> getDependencyIds() {
        return dependencyIds;
    }

    public int getMaxRetries() {
        lock.lock();
        try {
            return maxRetries;
        } finally {
            lock.unlock();
        }
    }

    public Duration getTimeout() {
        lock.lock();
        try {
            return timeout;
        } finally {
            lock.unlock();
        }
    }

    public JobStatus getStatus() {
        lock.lock();
        try {
            return status;
        } finally {
            lock.unlock();
        }
    }

    public Instant getScheduledAt() {
        lock.lock();
        try {
            return scheduledAt;
        } finally {
            lock.unlock();
        }
    }

    public Optional<Instant> getStartedAt() {
        lock.lock();
        try {
            return Optional.ofNullable(startedAt);
        } finally {
            lock.unlock();
        }
    }

    public Optional<Instant> getCompletedAt() {
        lock.lock();
        try {
            return Optional.ofNullable(completedAt);
        } finally {
            lock.unlock();
        }
    }

    public int getRetryCount() {
        lock.lock();
        try {
            return retryCount;
        } finally {
            lock.unlock();
        }
    }

    public long getExecutionSequence() {
        lock.lock();
        try {
            return executionSequence;
        } finally {
            lock.unlock();
        }
    }

    public Optional<String> getLastError() {
        lock.lock();
        try {
            return Optional.ofNullable(lastError);
        } finally {
            lock.unlock();
        }
    }

    public List<JobTransition> getTransitions() {
        lock.lock();
        try {
            return List.copyOf(transitions);
        } finally {
            lock.unlock();
        }
    }

    public List<JobExecutionAttempt> getExecutionAttempts() {
        lock.lock();
        try {
            return List.copyOf(executionAttempts);
        } finally {
            lock.unlock();
        }
    }

    public Optional<JobExecutionAttempt> findExecutionAttempt(int attemptNumber) {
        lock.lock();
        try {
            return executionAttempts.stream()
                    .filter(a -> a.attemptNumber() == attemptNumber)
                    .findFirst();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Immutable specification for reconstituting a persisted {@link Job}.
     */
    public record ReconstituteSpec(
            JobId id,
            String name,
            String jobType,
            String payload,
            JobStatus status,
            int priority,
            Duration estimatedDuration,
            Instant submittedAt,
            Instant scheduledAt,
            Instant deadline,
            Instant startedAt,
            Instant completedAt,
            Set<JobId> dependencyIds,
            int retryCount,
            int maxRetries,
            Duration timeout,
            long executionSequence,
            String lastError,
            List<JobTransition> transitions,
            List<JobExecutionAttempt> executionAttempts
    ) {
    }

    /**
     * Immutable point-in-time view of a {@link Job}'s state.
     */
    public record JobSnapshot(
            JobId id,
            String name,
            String jobType,
            JobStatus status,
            int priority,
            Duration estimatedDuration,
            Instant submittedAt,
            Instant scheduledAt,
            Instant deadline,
            Instant startedAt,
            Instant completedAt,
            int retryCount,
            int maxRetries,
            long executionSequence,
            String lastError,
            List<JobTransition> transitions,
            List<JobExecutionAttempt> executionAttempts
    ) {
    }

    /**
     * Fluent builder enforcing configuration invariants at construction time.
     */
    public static final class Builder {
        private JobId id;
        private final String name;
        private final String jobType;
        private String payload = "";
        private int priority = DEFAULT_PRIORITY;
        private Duration estimatedDuration = Duration.ZERO;
        private Instant submittedAt;
        private Instant scheduledAt;
        private Instant deadline;
        private final Set<JobId> dependencyIds = new LinkedHashSet<>();
        private int maxRetries = 0;
        private Duration timeout = DEFAULT_TIMEOUT;

        private Builder(String name, String jobType) {
            this.name = name;
            this.jobType = jobType;
        }

        public Builder id(JobId id) {
            this.id = id;
            return this;
        }

        public Builder payload(String payload) {
            this.payload = payload == null ? "" : payload;
            return this;
        }

        public Builder priority(int priority) {
            this.priority = priority;
            return this;
        }

        public Builder estimatedDuration(Duration estimatedDuration) {
            this.estimatedDuration = estimatedDuration;
            return this;
        }

        public Builder submittedAt(Instant submittedAt) {
            this.submittedAt = submittedAt;
            return this;
        }

        public Builder scheduledAt(Instant scheduledAt) {
            this.scheduledAt = scheduledAt;
            return this;
        }

        public Builder deadline(Instant deadline) {
            this.deadline = deadline;
            return this;
        }

        public Builder dependencyIds(Set<JobId> dependencyIds) {
            this.dependencyIds.clear();
            if (dependencyIds != null) {
                this.dependencyIds.addAll(dependencyIds);
            }
            return this;
        }

        public Builder addDependency(JobId dependencyId) {
            if (dependencyId == null) {
                throw new InvalidJobConfigurationException("Dependency JobId must not be null");
            }
            this.dependencyIds.add(dependencyId);
            return this;
        }

        public Builder maxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
            return this;
        }

        public Builder timeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        public Job build() {
            if (jobType == null || jobType.isBlank()) {
                throw new InvalidJobConfigurationException("Job type must not be null or blank");
            }
            this.id = this.id != null ? this.id : JobId.generate();
            this.submittedAt = this.submittedAt != null ? this.submittedAt : Instant.now();
            this.scheduledAt = this.scheduledAt != null ? this.scheduledAt : this.submittedAt;

            validateConfiguration(name, priority, estimatedDuration, scheduledAt, deadline, maxRetries, timeout);
            if (this.dependencyIds.contains(this.id)) {
                throw new InvalidJobConfigurationException("A job cannot depend on itself: " + this.id);
            }

            return new Job(this);
        }
    }
}
