package com.scheduler.core.queue;

import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobId;
import com.scheduler.core.model.JobStatus;
import com.scheduler.core.policy.SchedulingPolicy;
import com.scheduler.core.policy.SchedulingPolicyType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe priority queue for {@link JobStatus#READY} jobs.
 * <p>
 * Combines a {@link PriorityQueue} for O(log n) next-job selection with a {@link HashMap}
 * index for O(1) duplicate detection and fast cancellation lookup. Time-dependent policies
 * (such as {@link com.scheduler.core.policy.HybridSchedulingPolicy}) periodically re-heapify
 * against a frozen reference timestamp so aging updates ordering without ever violating the
 * binary heap invariant mid-operation.
 */
public final class ReadyJobQueue {

    private static final Logger log = LoggerFactory.getLogger(ReadyJobQueue.class);
    public static final Duration DEFAULT_AGING_REFRESH_INTERVAL = Duration.ofSeconds(1);

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<JobId, Job> jobsById = new HashMap<>();
    private final Duration agingRefreshInterval;

    private SchedulingPolicy policy;
    private PriorityQueue<Job> heap;
    private Instant lastRebalancedAt;

    public ReadyJobQueue(SchedulingPolicy initialPolicy, Instant initialTime) {
        this(initialPolicy, initialTime, DEFAULT_AGING_REFRESH_INTERVAL);
    }

    public ReadyJobQueue(SchedulingPolicy initialPolicy, Instant initialTime, Duration agingRefreshInterval) {
        this.policy = Objects.requireNonNull(initialPolicy, "initialPolicy must not be null");
        this.lastRebalancedAt = Objects.requireNonNull(initialTime, "initialTime must not be null");
        this.agingRefreshInterval = Objects.requireNonNull(agingRefreshInterval, "agingRefreshInterval must not be null");
        if (agingRefreshInterval.isNegative()) {
            throw new IllegalArgumentException("agingRefreshInterval must be non-negative");
        }
        this.heap = new PriorityQueue<>(initialPolicy.comparator(initialTime));
    }

    /**
     * Enqueues a {@link JobStatus#READY} job if it is not already queued.
     *
     * @return {@code true} if newly added, {@code false} if already present in the queue.
     * @throws IllegalStateException if the job is not currently in {@link JobStatus#READY} status.
     */
    public boolean enqueue(Job job, Instant now) {
        Objects.requireNonNull(job, "job must not be null");
        Objects.requireNonNull(now, "now must not be null");

        lock.lock();
        try {
            if (job.getStatus() != JobStatus.READY) {
                throw new IllegalStateException(
                        "Only READY jobs can enter ReadyJobQueue, job %s has status %s"
                                .formatted(job.getId(), job.getStatus()));
            }
            if (jobsById.containsKey(job.getId())) {
                return false;
            }
            rebalanceIfDueLocked(now);
            jobsById.put(job.getId(), job);
            heap.offer(job);
            log.debug("Enqueued READY job {} under policy {}", job.getId(), policy.type());
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Removes and returns the highest-urgency {@link JobStatus#READY} job according to the
     * active {@link SchedulingPolicy}, skipping any jobs cancelled while waiting in the queue.
     */
    public Optional<Job> poll(Instant now) {
        Objects.requireNonNull(now, "now must not be null");

        lock.lock();
        try {
            rebalanceIfDueLocked(now);
            while (!heap.isEmpty()) {
                Job candidate = heap.poll();
                jobsById.remove(candidate.getId());
                if (candidate.getStatus() == JobStatus.READY) {
                    return Optional.of(candidate);
                }
                log.debug("Discarded stale non-READY job {} (status={}) from ReadyJobQueue",
                        candidate.getId(), candidate.getStatus());
            }
            return Optional.empty();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Inspects the next eligible {@link JobStatus#READY} job without removing it.
     */
    public Optional<Job> peek(Instant now) {
        Objects.requireNonNull(now, "now must not be null");

        lock.lock();
        try {
            rebalanceIfDueLocked(now);
            while (!heap.isEmpty()) {
                Job head = heap.peek();
                if (head.getStatus() == JobStatus.READY) {
                    return Optional.of(head);
                }
                heap.poll();
                jobsById.remove(head.getId());
            }
            return Optional.empty();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Removes a job from the queue by ID (for example, upon cancellation).
     *
     * @return {@code true} if the job was present and removed.
     */
    public boolean remove(JobId jobId) {
        Objects.requireNonNull(jobId, "jobId must not be null");

        lock.lock();
        try {
            Job removed = jobsById.remove(jobId);
            if (removed == null) {
                return false;
            }
            heap.remove(removed);
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Switches the active scheduling policy at runtime and immediately re-orders queued jobs.
     */
    public void switchPolicy(SchedulingPolicy newPolicy, Instant now) {
        Objects.requireNonNull(newPolicy, "newPolicy must not be null");
        Objects.requireNonNull(now, "now must not be null");

        lock.lock();
        try {
            SchedulingPolicyType previous = this.policy.type();
            this.policy = newPolicy;
            rebalanceLocked(now);
            log.info("Switched scheduling policy from {} to {} with {} queued jobs",
                    previous, newPolicy.type(), jobsById.size());
        } finally {
            lock.unlock();
        }
    }

    /**
     * Explicitly rebuilds the internal heap using {@code now} as the evaluation timestamp.
     */
    public void rebalance(Instant now) {
        Objects.requireNonNull(now, "now must not be null");

        lock.lock();
        try {
            rebalanceLocked(now);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns an unmodifiable snapshot of all queued {@link JobStatus#READY} jobs sorted in
     * exact scheduled execution order at {@code now}.
     */
    public List<Job> snapshot(Instant now) {
        Objects.requireNonNull(now, "now must not be null");

        lock.lock();
        try {
            List<Job> ordered = new ArrayList<>(jobsById.size());
            for (Job job : jobsById.values()) {
                if (job.getStatus() == JobStatus.READY) {
                    ordered.add(job);
                }
            }
            ordered.sort(policy.comparator(now));
            return List.copyOf(ordered);
        } finally {
            lock.unlock();
        }
    }

    public boolean contains(JobId jobId) {
        Objects.requireNonNull(jobId, "jobId must not be null");
        lock.lock();
        try {
            return jobsById.containsKey(jobId);
        } finally {
            lock.unlock();
        }
    }

    public int size() {
        lock.lock();
        try {
            return jobsById.size();
        } finally {
            lock.unlock();
        }
    }

    public boolean isEmpty() {
        return size() == 0;
    }

    public SchedulingPolicyType activePolicyType() {
        lock.lock();
        try {
            return policy.type();
        } finally {
            lock.unlock();
        }
    }

    private void rebalanceIfDueLocked(Instant now) {
        if (!policy.isTimeDependent()) {
            return;
        }
        if (now.isAfter(lastRebalancedAt)
                && Duration.between(lastRebalancedAt, now).compareTo(agingRefreshInterval) >= 0) {
            rebalanceLocked(now);
        }
    }

    private void rebalanceLocked(Instant now) {
        Comparator<Job> comparator = policy.comparator(now);
        PriorityQueue<Job> rebuilt = new PriorityQueue<>(Math.max(11, jobsById.size()), comparator);
        jobsById.values().removeIf(job -> job.getStatus() != JobStatus.READY);
        rebuilt.addAll(jobsById.values());
        this.heap = rebuilt;
        this.lastRebalancedAt = now;
    }
}
