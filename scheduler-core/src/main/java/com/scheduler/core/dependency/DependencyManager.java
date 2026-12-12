package com.scheduler.core.dependency;

import com.scheduler.core.exception.InvalidDependencyException;
import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobId;
import com.scheduler.core.model.JobStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe coordinator combining {@link DependencyGraph} with {@link Job} lifecycle
 * state to gate readiness, release downstream jobs upon completion, and propagate
 * upstream failures or cancellations according to {@link DependencyFailurePolicy}.
 */
public final class DependencyManager {

    private static final Logger log = LoggerFactory.getLogger(DependencyManager.class);

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<JobId, Job> jobsById = new HashMap<>();
    private final DependencyFailurePolicy failurePolicy;
    private DependencyGraph graph = new DependencyGraph();

    public DependencyManager() {
        this(DependencyFailurePolicy.FAIL_CASCADE);
    }

    public DependencyManager(DependencyFailurePolicy failurePolicy) {
        this.failurePolicy = Objects.requireNonNull(failurePolicy, "failurePolicy must not be null");
    }

    public DependencyFailurePolicy getFailurePolicy() {
        return failurePolicy;
    }

    /**
     * Registers a single job and its declared prerequisites, transitioning it to
     * {@link JobStatus#READY} if eligible or {@link JobStatus#WAITING} otherwise.
     *
     * @return {@code true} if the job immediately became {@link JobStatus#READY}.
     */
    public boolean registerJob(Job job, Instant now) {
        Objects.requireNonNull(job, "job must not be null");
        Objects.requireNonNull(now, "now must not be null");

        lock.lock();
        try {
            if (jobsById.containsKey(job.getId())) {
                throw new InvalidDependencyException("Job already registered: " + job.getId());
            }

            DependencyGraph staged = graph.copy();
            staged.addNode(job.getId());
            for (JobId prereqId : job.getDependencyIds()) {
                Job prereq = jobsById.get(prereqId);
                if (prereq == null) {
                    throw new InvalidDependencyException(
                            "Job %s declares unknown prerequisite %s".formatted(job.getId(), prereqId));
                }
                validatePrerequisiteStateForLinking(prereq);
                staged.addDependency(job.getId(), prereqId);
            }

            this.graph = staged;
            jobsById.put(job.getId(), job);
            return initializeRegisteredJobStateLocked(job, now);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Atomically validates and registers a batch of jobs (allowing forward/inter-batch
     * dependencies). If any job has a missing dependency, cycle, or invalid state, nothing
     * is committed.
     *
     * @return jobs from the batch that immediately entered {@link JobStatus#READY} in topological order.
     */
    public List<Job> registerBatch(Collection<Job> jobs, Instant now) {
        Objects.requireNonNull(jobs, "jobs must not be null");
        Objects.requireNonNull(now, "now must not be null");

        lock.lock();
        try {
            Map<JobId, Job> batchById = new HashMap<>(jobs.size());
            for (Job job : jobs) {
                Objects.requireNonNull(job, "batch cannot contain null job");
                if (jobsById.containsKey(job.getId()) || batchById.putIfAbsent(job.getId(), job) != null) {
                    throw new InvalidDependencyException("Duplicate JobId in registration batch: " + job.getId());
                }
            }

            DependencyGraph staged = graph.copy();
            for (Job job : jobs) {
                staged.addNode(job.getId());
            }
            for (Job job : jobs) {
                for (JobId prereqId : job.getDependencyIds()) {
                    Job existing = jobsById.get(prereqId);
                    Job inBatch = batchById.get(prereqId);
                    if (existing == null && inBatch == null) {
                        throw new InvalidDependencyException(
                                "Job %s declares unknown prerequisite %s".formatted(job.getId(), prereqId));
                    }
                    if (existing != null) {
                        validatePrerequisiteStateForLinking(existing);
                    }
                    staged.addDependency(job.getId(), prereqId);
                }
            }

            List<JobId> topoOrder = staged.topologicalSort();
            this.graph = staged;
            jobsById.putAll(batchById);

            List<Job> readyJobs = new ArrayList<>();
            for (JobId id : topoOrder) {
                Job batchJob = batchById.get(id);
                if (batchJob != null && initializeRegisteredJobStateLocked(batchJob, now)) {
                    readyJobs.add(batchJob);
                }
            }
            return List.copyOf(readyJobs);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Restores persisted/reconstituted jobs and their dependency edges atomically in
     * topological order without replaying lifecycle transitions or altering stored statuses.
     */
    public List<Job> restoreBatch(Collection<Job> jobs) {
        Objects.requireNonNull(jobs, "jobs must not be null");

        lock.lock();
        try {
            Map<JobId, Job> batchById = new HashMap<>(jobs.size());
            for (Job job : jobs) {
                Objects.requireNonNull(job, "restore batch cannot contain null job");
                if (jobsById.containsKey(job.getId()) || batchById.putIfAbsent(job.getId(), job) != null) {
                    throw new InvalidDependencyException("Duplicate JobId in restore batch: " + job.getId());
                }
            }

            DependencyGraph staged = graph.copy();
            for (Job job : jobs) {
                staged.addNode(job.getId());
            }
            for (Job job : jobs) {
                for (JobId prereqId : job.getDependencyIds()) {
                    if (!jobsById.containsKey(prereqId) && !batchById.containsKey(prereqId)) {
                        throw new InvalidDependencyException(
                                "Restored job %s references missing prerequisite %s".formatted(job.getId(), prereqId));
                    }
                    staged.addDependency(job.getId(), prereqId);
                }
            }

            List<JobId> topoOrder = staged.topologicalSort();
            this.graph = staged;
            jobsById.putAll(batchById);

            List<Job> ordered = new ArrayList<>(jobs.size());
            for (JobId id : topoOrder) {
                Job restored = batchById.get(id);
                if (restored != null) {
                    ordered.add(restored);
                }
            }
            return List.copyOf(ordered);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Dynamically adds a dependency between two already-registered jobs after verifying
     * lifecycle eligibility and acyclicity.
     */
    public boolean addDependency(JobId dependentId, JobId prerequisiteId) {
        Objects.requireNonNull(dependentId, "dependentId must not be null");
        Objects.requireNonNull(prerequisiteId, "prerequisiteId must not be null");

        lock.lock();
        try {
            Job dependent = requireRegisteredJobLocked(dependentId);
            Job prerequisite = requireRegisteredJobLocked(prerequisiteId);

            JobStatus dependentStatus = dependent.getStatus();
            if (dependentStatus != JobStatus.CREATED && dependentStatus != JobStatus.WAITING) {
                throw new InvalidDependencyException(
                        "Cannot add prerequisite to job %s in status %s".formatted(dependentId, dependentStatus));
            }
            validatePrerequisiteStateForLinking(prerequisite);
            return graph.addDependency(dependentId, prerequisiteId);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns {@code true} if every registered prerequisite of {@code jobId} is {@link JobStatus#COMPLETED}.
     */
    public boolean areAllPrerequisitesCompleted(JobId jobId) {
        Objects.requireNonNull(jobId, "jobId must not be null");
        lock.lock();
        try {
            requireRegisteredJobLocked(jobId);
            return areAllPrerequisitesCompletedLocked(jobId);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Releases any direct dependents of {@code completedJobId} whose prerequisites are all
     * {@link JobStatus#COMPLETED} and whose {@code scheduledAt} has arrived.
     *
     * @return newly promoted {@link JobStatus#READY} jobs.
     */
    public List<Job> onJobCompleted(JobId completedJobId, Instant now) {
        Objects.requireNonNull(completedJobId, "completedJobId must not be null");
        Objects.requireNonNull(now, "now must not be null");

        lock.lock();
        try {
            Job completedJob = requireRegisteredJobLocked(completedJobId);
            if (completedJob.getStatus() != JobStatus.COMPLETED) {
                throw new InvalidDependencyException(
                        "Cannot release dependents for non-completed job %s (status=%s)"
                                .formatted(completedJobId, completedJob.getStatus()));
            }

            List<Job> newlyReady = new ArrayList<>();
            for (JobId dependentId : graph.getDependents(completedJobId)) {
                Job dependent = jobsById.get(dependentId);
                if (dependent == null) {
                    continue;
                }
                if (areAllPrerequisitesCompletedLocked(dependentId)
                        && dependent.promoteToReady(now, true, "All prerequisites completed")) {
                    newlyReady.add(dependent);
                }
            }
            return List.copyOf(newlyReady);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Applies the configured {@link DependencyFailurePolicy} when an upstream prerequisite fails.
     *
     * @return downstream jobs whose state transitioned as a result of the failure.
     */
    public List<Job> onJobFailed(JobId failedJobId, Instant now) {
        Objects.requireNonNull(failedJobId, "failedJobId must not be null");
        Objects.requireNonNull(now, "now must not be null");

        lock.lock();
        try {
            Job failedJob = requireRegisteredJobLocked(failedJobId);
            if (failedJob.getStatus() != JobStatus.FAILED) {
                throw new InvalidDependencyException(
                        "onJobFailed called for job %s in status %s".formatted(failedJobId, failedJob.getStatus()));
            }
            if (failurePolicy == DependencyFailurePolicy.KEEP_WAITING) {
                return List.of();
            }

            List<Job> affected = new ArrayList<>();
            String reason = "Prerequisite job %s failed".formatted(failedJobId);
            for (JobId dependentId : graph.getTransitiveDependents(failedJobId)) {
                Job dependent = jobsById.get(dependentId);
                if (dependent == null) {
                    continue;
                }
                if (failurePolicy == DependencyFailurePolicy.FAIL_CASCADE) {
                    if (markDownstreamFailedLocked(dependent, now, reason)) {
                        affected.add(dependent);
                    }
                } else if (failurePolicy == DependencyFailurePolicy.CANCEL_CASCADE) {
                    if (cancelIfPendingLocked(dependent, now, reason)) {
                        affected.add(dependent);
                    }
                }
            }
            if (!affected.isEmpty()) {
                log.info("Propagated failure of job {} ({}) to {} downstream jobs",
                        failedJobId, failurePolicy, affected.size());
            }
            return List.copyOf(affected);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Propagates cancellation to transitive waiting/created/ready downstream dependents
     * whenever a prerequisite is cancelled (since {@code CANCELLED} is strictly terminal).
     */
    public List<Job> onJobCancelled(JobId cancelledJobId, Instant now) {
        Objects.requireNonNull(cancelledJobId, "cancelledJobId must not be null");
        Objects.requireNonNull(now, "now must not be null");

        lock.lock();
        try {
            Job cancelledJob = requireRegisteredJobLocked(cancelledJobId);
            if (cancelledJob.getStatus() != JobStatus.CANCELLED) {
                throw new InvalidDependencyException(
                        "onJobCancelled called for job %s in status %s".formatted(cancelledJobId, cancelledJob.getStatus()));
            }
            if (failurePolicy == DependencyFailurePolicy.KEEP_WAITING) {
                // Even under KEEP_WAITING, a CANCELLED prerequisite can never complete.
                log.info("Cancelling dependents of terminal cancelled prerequisite {}", cancelledJobId);
            }
            List<Job> affected = new ArrayList<>();
            String reason = "Prerequisite job %s was cancelled".formatted(cancelledJobId);
            for (JobId dependentId : graph.getTransitiveDependents(cancelledJobId)) {
                Job dependent = jobsById.get(dependentId);
                if (dependent != null && cancelIfPendingLocked(dependent, now, reason)) {
                    affected.add(dependent);
                }
            }
            return List.copyOf(affected);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Evaluates all registered {@link JobStatus#WAITING} jobs and promotes any whose
     * {@code scheduledAt} has arrived and whose prerequisites have all completed.
     */
    public List<Job> promoteEligibleWaitingJobs(Instant now) {
        Objects.requireNonNull(now, "now must not be null");

        lock.lock();
        try {
            List<Job> promoted = new ArrayList<>();
            for (Job job : jobsById.values()) {
                if (job.getStatus() == JobStatus.WAITING
                        && areAllPrerequisitesCompletedLocked(job.getId())
                        && job.promoteToReady(now, true, "Schedule and dependencies satisfied")) {
                    promoted.add(job);
                }
            }
            return List.copyOf(promoted);
        } finally {
            lock.unlock();
        }
    }

    public List<JobId> topologicalOrder() {
        lock.lock();
        try {
            return graph.topologicalSort();
        } finally {
            lock.unlock();
        }
    }

    public Set<JobId> getPrerequisites(JobId jobId) {
        lock.lock();
        try {
            return graph.getPrerequisites(jobId);
        } finally {
            lock.unlock();
        }
    }

    public Set<JobId> getDependents(JobId jobId) {
        lock.lock();
        try {
            return graph.getDependents(jobId);
        } finally {
            lock.unlock();
        }
    }

    public Optional<Job> findJob(JobId jobId) {
        Objects.requireNonNull(jobId, "jobId must not be null");
        lock.lock();
        try {
            return Optional.ofNullable(jobsById.get(jobId));
        } finally {
            lock.unlock();
        }
    }

    public int jobCount() {
        lock.lock();
        try {
            return jobsById.size();
        } finally {
            lock.unlock();
        }
    }

    public int waitingJobCount() {
        lock.lock();
        try {
            int count = 0;
            for (Job job : jobsById.values()) {
                if (job.getStatus() == JobStatus.WAITING) {
                    count++;
                }
            }
            return count;
        } finally {
            lock.unlock();
        }
    }

    public List<Job> listAllJobs() {
        lock.lock();
        try {
            return List.copyOf(jobsById.values());
        } finally {
            lock.unlock();
        }
    }

    /**
     * Removes a non-running job from the registry and dependency graph provided no
     * non-terminal downstream job still depends on it.
     */
    public void removeJob(JobId jobId) {
        Objects.requireNonNull(jobId, "jobId must not be null");
        lock.lock();
        try {
            Job job = requireRegisteredJobLocked(jobId);
            if (job.getStatus() == JobStatus.RUNNING) {
                throw new InvalidDependencyException("Cannot remove running job: " + jobId);
            }
            for (JobId dependentId : graph.getDependents(jobId)) {
                Job dependent = jobsById.get(dependentId);
                if (dependent != null && !dependent.getStatus().isTerminal()) {
                    throw new InvalidDependencyException(
                            "Cannot remove job %s while non-terminal dependent %s exists"
                                    .formatted(jobId, dependentId));
                }
            }
            graph.removeNode(jobId);
            jobsById.remove(jobId);
        } finally {
            lock.unlock();
        }
    }

    private boolean initializeRegisteredJobStateLocked(Job job, Instant now) {
        if (job.getStatus() != JobStatus.CREATED) {
            return job.getStatus() == JobStatus.READY;
        }
        boolean depsCompleted = areAllPrerequisitesCompletedLocked(job.getId());
        if (job.promoteToReady(now, depsCompleted, "Eligible upon registration")) {
            return true;
        }
        job.submitToWait(now, depsCompleted ? "Waiting for scheduledAt" : "Waiting for prerequisites");
        return false;
    }

    private void validatePrerequisiteStateForLinking(Job prereq) {
        JobStatus status = prereq.getStatus();
        if (status == JobStatus.CANCELLED) {
            throw new InvalidDependencyException(
                    "Cannot depend on cancelled job: " + prereq.getId());
        }
        if (status == JobStatus.FAILED && failurePolicy != DependencyFailurePolicy.KEEP_WAITING) {
            throw new InvalidDependencyException(
                    "Cannot depend on failed job %s under policy %s".formatted(prereq.getId(), failurePolicy));
        }
    }

    private Job requireRegisteredJobLocked(JobId jobId) {
        Job job = jobsById.get(jobId);
        if (job == null) {
            throw new InvalidDependencyException("Unknown job in DependencyManager: " + jobId);
        }
        return job;
    }

    private boolean areAllPrerequisitesCompletedLocked(JobId jobId) {
        for (JobId prereqId : graph.getPrerequisites(jobId)) {
            Job prereq = jobsById.get(prereqId);
            if (prereq == null || prereq.getStatus() != JobStatus.COMPLETED) {
                return false;
            }
        }
        return true;
    }

    private boolean markDownstreamFailedLocked(Job dependent, Instant now, String reason) {
        JobStatus status = dependent.getStatus();
        if (status == JobStatus.CREATED) {
            dependent.submitToWait(now, "Admitted prior to cascade failure");
            dependent.fail(now, reason);
            return true;
        }
        if (status == JobStatus.WAITING) {
            dependent.fail(now, reason);
            return true;
        }
        return false;
    }

    private boolean cancelIfPendingLocked(Job dependent, Instant now, String reason) {
        JobStatus status = dependent.getStatus();
        if (status == JobStatus.CREATED || status == JobStatus.WAITING || status == JobStatus.READY) {
            return dependent.tryCancel(now, reason);
        }
        return false;
    }
}
