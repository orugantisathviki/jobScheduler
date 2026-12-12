package com.scheduler.core.execution;

import com.scheduler.core.dependency.DependencyFailurePolicy;
import com.scheduler.core.dependency.DependencyManager;
import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobExecutionAttempt;
import com.scheduler.core.model.JobId;
import com.scheduler.core.model.JobStatus;
import com.scheduler.core.model.RetryDecision;
import com.scheduler.core.policy.SchedulingPolicy;
import com.scheduler.core.policy.SchedulingPolicyType;
import com.scheduler.core.queue.ReadyJobQueue;
import com.scheduler.core.retry.DefaultFailureClassifier;
import com.scheduler.core.retry.ExponentialBackoffRetryPolicy;
import com.scheduler.core.retry.FailureClassifier;
import com.scheduler.core.retry.RetryPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Core orchestration engine uniting {@link DependencyManager}, {@link ReadyJobQueue},
 * {@link JobHandlerRegistry}, {@link WorkerPool}, {@link RetryPolicy}, and {@link TimeoutScheduler}.
 * <p>
 * Runs a single event-driven dispatcher thread that wakes immediately upon job submission,
 * dependency release, retry scheduling, or worker completion, plus periodically promotes
 * delayed {@code scheduledAt} and retry-backoff {@code WAITING} jobs.
 */
public final class JobExecutionEngine implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(JobExecutionEngine.class);
    public static final Duration DEFAULT_SCHEDULE_POLL_INTERVAL = Duration.ofMillis(100);

    private final DependencyManager dependencyManager;
    private final ReadyJobQueue readyQueue;
    private final JobHandlerRegistry handlerRegistry;
    private final WorkerPool workerPool;
    private final TimeoutScheduler timeoutScheduler;
    private final boolean ownsTimeoutScheduler;
    private final JobPersistencePort persistencePort;
    private final SchedulerMetricsListener metricsListener;
    private final Clock clock;
    private final Duration schedulePollInterval;

    private final ConcurrentMap<JobId, CompletableFuture<JobExecutionResult>> completionFutures =
            new ConcurrentHashMap<>();
    private final Set<JobId> cancelledRunningIds = ConcurrentHashMap.newKeySet();

    private final ReentrantLock dispatchLock = new ReentrantLock();
    private final Condition dispatchCondition = dispatchLock.newCondition();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private boolean wakeRequested = false;
    private Thread dispatcherThread;
    private volatile Instant engineStartedAt;

    public JobExecutionEngine(
            SchedulingPolicy initialPolicy,
            int workerCount,
            JobHandlerRegistry handlerRegistry
    ) {
        this(
                new DependencyManager(DependencyFailurePolicy.FAIL_CASCADE),
                initialPolicy,
                workerCount,
                handlerRegistry,
                Clock.systemUTC(),
                DEFAULT_SCHEDULE_POLL_INTERVAL
        );
    }

    public JobExecutionEngine(
            DependencyManager dependencyManager,
            SchedulingPolicy initialPolicy,
            int workerCount,
            JobHandlerRegistry handlerRegistry,
            Clock clock,
            Duration schedulePollInterval
    ) {
        this(
                dependencyManager,
                initialPolicy,
                workerCount,
                handlerRegistry,
                clock,
                schedulePollInterval,
                ExponentialBackoffRetryPolicy.defaults(),
                DefaultFailureClassifier.defaults(),
                new ScheduledExecutorTimeoutScheduler(),
                JobPersistencePort.NO_OP,
                SchedulerMetricsListener.NO_OP,
                true
        );
    }

    public JobExecutionEngine(
            DependencyManager dependencyManager,
            SchedulingPolicy initialPolicy,
            int workerCount,
            JobHandlerRegistry handlerRegistry,
            Clock clock,
            Duration schedulePollInterval,
            RetryPolicy retryPolicy,
            FailureClassifier failureClassifier,
            TimeoutScheduler timeoutScheduler
    ) {
        this(
                dependencyManager,
                initialPolicy,
                workerCount,
                handlerRegistry,
                clock,
                schedulePollInterval,
                retryPolicy,
                failureClassifier,
                timeoutScheduler,
                JobPersistencePort.NO_OP,
                SchedulerMetricsListener.NO_OP,
                false
        );
    }

    public JobExecutionEngine(
            DependencyManager dependencyManager,
            SchedulingPolicy initialPolicy,
            int workerCount,
            JobHandlerRegistry handlerRegistry,
            Clock clock,
            Duration schedulePollInterval,
            RetryPolicy retryPolicy,
            FailureClassifier failureClassifier,
            TimeoutScheduler timeoutScheduler,
            JobPersistencePort persistencePort
    ) {
        this(
                dependencyManager,
                initialPolicy,
                workerCount,
                handlerRegistry,
                clock,
                schedulePollInterval,
                retryPolicy,
                failureClassifier,
                timeoutScheduler,
                persistencePort,
                SchedulerMetricsListener.NO_OP,
                false
        );
    }

    public JobExecutionEngine(
            DependencyManager dependencyManager,
            SchedulingPolicy initialPolicy,
            int workerCount,
            JobHandlerRegistry handlerRegistry,
            Clock clock,
            Duration schedulePollInterval,
            RetryPolicy retryPolicy,
            FailureClassifier failureClassifier,
            TimeoutScheduler timeoutScheduler,
            JobPersistencePort persistencePort,
            SchedulerMetricsListener metricsListener
    ) {
        this(
                dependencyManager,
                initialPolicy,
                workerCount,
                handlerRegistry,
                clock,
                schedulePollInterval,
                retryPolicy,
                failureClassifier,
                timeoutScheduler,
                persistencePort,
                metricsListener,
                false
        );
    }

    private JobExecutionEngine(
            DependencyManager dependencyManager,
            SchedulingPolicy initialPolicy,
            int workerCount,
            JobHandlerRegistry handlerRegistry,
            Clock clock,
            Duration schedulePollInterval,
            RetryPolicy retryPolicy,
            FailureClassifier failureClassifier,
            TimeoutScheduler timeoutScheduler,
            JobPersistencePort persistencePort,
            SchedulerMetricsListener metricsListener,
            boolean ownsTimeoutScheduler
    ) {
        this.dependencyManager = Objects.requireNonNull(dependencyManager, "dependencyManager must not be null");
        Objects.requireNonNull(initialPolicy, "initialPolicy must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.readyQueue = new ReadyJobQueue(initialPolicy, clock.instant());
        this.handlerRegistry = Objects.requireNonNull(handlerRegistry, "handlerRegistry must not be null");
        this.timeoutScheduler = Objects.requireNonNull(timeoutScheduler, "timeoutScheduler must not be null");
        this.persistencePort = Objects.requireNonNull(persistencePort, "persistencePort must not be null");
        this.metricsListener = Objects.requireNonNull(metricsListener, "metricsListener must not be null");
        this.ownsTimeoutScheduler = ownsTimeoutScheduler;
        this.workerPool = new WorkerPool(
                workerCount,
                clock,
                Objects.requireNonNull(retryPolicy, "retryPolicy must not be null"),
                Objects.requireNonNull(failureClassifier, "failureClassifier must not be null"),
                timeoutScheduler,
                persistencePort,
                metricsListener
        );
        this.schedulePollInterval = Objects.requireNonNull(schedulePollInterval, "schedulePollInterval must not be null");
        if (schedulePollInterval.isZero() || schedulePollInterval.isNegative()) {
            throw new IllegalArgumentException("schedulePollInterval must be strictly positive");
        }
    }

    /**
     * Starts the background dispatcher loop. Idempotent if already started.
     */
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        this.engineStartedAt = clock.instant();
        dispatcherThread = new Thread(this::runDispatchLoop, "scheduler-dispatcher");
        dispatcherThread.setDaemon(true);
        dispatcherThread.start();
        log.info("JobExecutionEngine started with {} workers and policy {}",
                workerPool.workerCount(), readyQueue.activePolicyType());
    }

    /**
     * Submits a single job into the scheduling engine.
     */
    public CompletableFuture<JobExecutionResult> submit(Job job) {
        return submit(job, ignored -> {
        });
    }

    /**
     * Submits a single job and executes {@code beforeReadyEnqueue} after dependency validation
     * and before the job is placed in {@link ReadyJobQueue}.
     */
    public CompletableFuture<JobExecutionResult> submit(Job job, Consumer<Job> beforeReadyEnqueue) {
        Objects.requireNonNull(job, "job must not be null");
        Objects.requireNonNull(beforeReadyEnqueue, "beforeReadyEnqueue must not be null");
        Instant now = clock.instant();
        CompletableFuture<JobExecutionResult> future = completionFutures.computeIfAbsent(
                job.getId(), ignored -> new CompletableFuture<>());

        boolean immediatelyReady = dependencyManager.registerJob(job, now);
        try {
            beforeReadyEnqueue.accept(job);
        } catch (RuntimeException persistenceFailure) {
            dependencyManager.removeJob(job.getId());
            completionFutures.remove(job.getId());
            throw persistenceFailure;
        }
        log.info("Job submitted jobId={} jobType={} jobStatus={} executionSequence={}",
                job.getId(), job.getJobType(), job.getStatus(), job.getExecutionSequence());
        notifyMetricsSafely(() -> metricsListener.onJobSubmitted(job));
        if (immediatelyReady) {
            readyQueue.enqueue(job, now);
            signalDispatcher();
        }
        return future;
    }

    /**
     * Atomically validates and submits a batch of interdependent jobs.
     */
    public List<CompletableFuture<JobExecutionResult>> submitBatch(Collection<Job> jobs) {
        Objects.requireNonNull(jobs, "jobs must not be null");
        Instant now = clock.instant();
        List<Job> readyJobs = dependencyManager.registerBatch(jobs, now);

        for (Job job : jobs) {
            log.info("Job submitted jobId={} jobType={} jobStatus={} executionSequence={}",
                    job.getId(), job.getJobType(), job.getStatus(), job.getExecutionSequence());
            notifyMetricsSafely(() -> metricsListener.onJobSubmitted(job));
        }

        List<CompletableFuture<JobExecutionResult>> futures = jobs.stream()
                .map(job -> completionFutures.computeIfAbsent(job.getId(), ignored -> new CompletableFuture<>()))
                .toList();

        for (Job readyJob : readyJobs) {
            readyQueue.enqueue(readyJob, now);
        }
        if (!readyJobs.isEmpty()) {
            signalDispatcher();
        }
        return futures;
    }

    /**
     * Restores persisted/reconstituted jobs into {@link DependencyManager} and enqueues
     * {@link JobStatus#READY} jobs without replaying lifecycle transitions. Intended for
     * startup recovery prior to {@link #start()}.
     */
    public void restoreJobs(Collection<Job> recoveredJobs) {
        Objects.requireNonNull(recoveredJobs, "recoveredJobs must not be null");
        if (recoveredJobs.isEmpty()) {
            return;
        }
        Instant now = clock.instant();
        List<Job> ordered = dependencyManager.restoreBatch(recoveredJobs);
        for (Job job : ordered) {
            if (!job.getStatus().isTerminal()) {
                completionFutures.computeIfAbsent(job.getId(), ignored -> new CompletableFuture<>());
            }
            if (job.getStatus() == JobStatus.READY) {
                readyQueue.enqueue(job, now);
            }
        }

        // Reconcile any uncascaded terminal prerequisite effects and time-eligible waiting jobs
        for (Job job : ordered) {
            if (job.getStatus() == JobStatus.CANCELLED) {
                List<Job> affected = dependencyManager.onJobCancelled(job.getId(), now);
                for (Job dep : affected) {
                    readyQueue.remove(dep.getId());
                    completeTerminalFuture(dep.getId(), JobStatus.CANCELLED, now, "Prerequisite job cancelled");
                }
                if (!affected.isEmpty()) {
                    persistencePort.persistDependencyEffects(affected);
                }
            } else if (job.getStatus() == JobStatus.FAILED) {
                List<Job> affected = dependencyManager.onJobFailed(job.getId(), now);
                for (Job dep : affected) {
                    readyQueue.remove(dep.getId());
                    completeTerminalFuture(dep.getId(), dep.getStatus(), now,
                            dep.getLastError().orElse("Prerequisite job failed"));
                }
                if (!affected.isEmpty()) {
                    persistencePort.persistDependencyEffects(affected);
                }
            }
        }

        List<Job> promoted = dependencyManager.promoteEligibleWaitingJobs(now);
        if (!promoted.isEmpty()) {
            persistencePort.persistPromotedJobs(promoted);
            for (Job readyJob : promoted) {
                readyQueue.enqueue(readyJob, now);
            }
        }
        signalDispatcher();
    }

    /**
     * Requests cancellation of a job (queued, retry-waiting, or actively running) and cascades
     * cancellation to its downstream dependents.
     *
     * @return {@code true} if the job transitioned to {@link JobStatus#CANCELLED}.
     */
    public boolean cancel(JobId jobId, String reason) {
        Objects.requireNonNull(jobId, "jobId must not be null");
        Job job = dependencyManager.findJob(jobId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown job: " + jobId));

        Instant now = clock.instant();
        Optional<JobStatus> previousStatusOpt = job.tryCancelReturningPrevious(now, reason);
        if (previousStatusOpt.isEmpty()) {
            return false;
        }
        JobStatus previousStatus = previousStatusOpt.get();

        readyQueue.remove(jobId);
        boolean wasRunning = workerPool.cancelIfRunning(jobId);

        List<Job> cascadeCancelled = dependencyManager.onJobCancelled(jobId, now);
        for (Job dependent : cascadeCancelled) {
            readyQueue.remove(dependent.getId());
            completeTerminalFuture(dependent.getId(), JobStatus.CANCELLED, now, "Cascade cancelled");
        }
        persistencePort.persistCancellation(job, cascadeCancelled);

        if (wasRunning || previousStatus == JobStatus.RUNNING) {
            cancelledRunningIds.add(jobId);
        }
        log.info("Job cancelled jobId={} executionSequence={} jobStatus=CANCELLED cascadeCount={} failureReason={}",
                jobId, job.getExecutionSequence(), cascadeCancelled.size(), reason);
        notifyMetricsSafely(() -> {
            metricsListener.onJobCancelled(job);
            for (Job dependent : cascadeCancelled) {
                metricsListener.onJobCancelled(dependent);
            }
        });

        if (!wasRunning || previousStatus != JobStatus.RUNNING) {
            completeTerminalFuture(jobId, JobStatus.CANCELLED, now, reason);
        }
        signalDispatcher();
        return true;
    }

    /**
     * Manually retries a {@link JobStatus#FAILED} job, re-enqueueing it immediately if all
     * prerequisites have completed.
     */
    public CompletableFuture<JobExecutionResult> retryJob(JobId jobId, String reason) {
        return retryJob(jobId, reason, ignored -> {
        });
    }

    /**
     * Manually retries a {@link JobStatus#FAILED} job and executes {@code beforeReadyEnqueue}
     * before placing the job into {@link ReadyJobQueue}.
     */
    public CompletableFuture<JobExecutionResult> retryJob(
            JobId jobId,
            String reason,
            Consumer<Job> beforeReadyEnqueue
    ) {
        Objects.requireNonNull(jobId, "jobId must not be null");
        Objects.requireNonNull(beforeReadyEnqueue, "beforeReadyEnqueue must not be null");
        Job job = dependencyManager.findJob(jobId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown job: " + jobId));

        Instant now = clock.instant();
        boolean depsCompleted = dependencyManager.areAllPrerequisitesCompleted(jobId);
        job.manualRetry(now, depsCompleted, reason);
        beforeReadyEnqueue.accept(job);

        log.info("Manual retry scheduled jobId={} executionSequence={} jobStatus={} retryCount={} nextRetryAt={}",
                jobId, job.getExecutionSequence(), job.getStatus(), job.getRetryCount(), job.getScheduledAt());
        notifyMetricsSafely(() -> metricsListener.onRetryScheduled(job, job.getScheduledAt()));

        CompletableFuture<JobExecutionResult> freshFuture = new CompletableFuture<>();
        completionFutures.put(jobId, freshFuture);
        if (job.getStatus() == JobStatus.READY) {
            readyQueue.enqueue(job, now);
            signalDispatcher();
        }
        return freshFuture;
    }

    /**
     * Removes a non-running job from the engine, cancelling it first if still pending.
     */
    public void deleteJob(JobId jobId) {
        Objects.requireNonNull(jobId, "jobId must not be null");
        Job job = dependencyManager.findJob(jobId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown job: " + jobId));

        if (job.getStatus() == JobStatus.RUNNING) {
            throw new IllegalStateException("Cannot delete a running job; cancel it first: " + jobId);
        }

        Instant now = clock.instant();
        if (!job.getStatus().isTerminal() && job.getStatus() != JobStatus.FAILED) {
            job.tryCancel(now, "Cancelled prior to deletion");
        }
        readyQueue.remove(jobId);
        dependencyManager.removeJob(jobId);
        completionFutures.remove(jobId);
    }

    /**
     * Re-evaluates queue ordering after pending job configuration updates.
     */
    public void rebalanceQueue() {
        readyQueue.rebalance(clock.instant());
        signalDispatcher();
    }

    /**
     * Prompts the dispatcher to re-evaluate delayed and retry-waiting jobs immediately.
     */
    public void triggerScheduleCheck() {
        signalDispatcher();
    }

    /**
     * Switches the active scheduling algorithm at runtime.
     */
    public void switchSchedulingPolicy(SchedulingPolicy newPolicy) {
        readyQueue.switchPolicy(newPolicy, clock.instant());
        signalDispatcher();
    }

    public SchedulingPolicyType activePolicyType() {
        return readyQueue.activePolicyType();
    }

    public Optional<Job> findJob(JobId jobId) {
        return dependencyManager.findJob(jobId);
    }

    public List<Job> allJobsSnapshot() {
        return dependencyManager.listAllJobs();
    }

    public Optional<Instant> engineStartedAt() {
        return Optional.ofNullable(engineStartedAt);
    }

    public List<JobExecutionAttempt> executionHistory(JobId jobId) {
        return dependencyManager.findJob(jobId)
                .map(Job::getExecutionAttempts)
                .orElseThrow(() -> new IllegalArgumentException("Unknown job: " + jobId));
    }

    public Optional<CompletableFuture<JobExecutionResult>> completionFuture(JobId jobId) {
        return Optional.ofNullable(completionFutures.get(jobId));
    }

    public List<Job> queuedJobsSnapshot() {
        return readyQueue.snapshot(clock.instant());
    }

    public int readyQueueSize() {
        return readyQueue.size();
    }

    public int waitingQueueSize() {
        return dependencyManager.waitingJobCount();
    }

    public List<WorkerSnapshot> workerSnapshots() {
        return workerPool.snapshots();
    }

    public int totalWorkerCount() {
        return workerPool.workerCount();
    }

    public int availableWorkerCount() {
        return workerPool.availableWorkerCount();
    }

    public int activeWorkerCount() {
        return workerPool.activeWorkerCount();
    }

    public boolean isRunning() {
        return running.get();
    }

    /**
     * Gracefully stops dispatching new work and awaits completion of running tasks.
     */
    public boolean shutdown(Duration timeout) throws InterruptedException {
        running.set(false);
        signalDispatcher();
        if (dispatcherThread != null) {
            dispatcherThread.join(timeout.toMillis());
        }
        boolean terminated = workerPool.shutdownAndAwait(timeout);
        if (ownsTimeoutScheduler) {
            timeoutScheduler.close();
        }
        return terminated;
    }

    @Override
    public void close() {
        running.set(false);
        signalDispatcher();
        if (dispatcherThread != null) {
            try {
                dispatcherThread.join(2_000);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        workerPool.close();
        if (ownsTimeoutScheduler) {
            timeoutScheduler.close();
        }
    }

    private void runDispatchLoop() {
        while (running.get()) {
            try {
                dispatchCycle();
                awaitNextCycle();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable ex) {
                log.error("Unexpected error in scheduler dispatch loop", ex);
            }
        }
    }

    private void dispatchCycle() {
        Instant now = clock.instant();
        List<Job> timePromoted = dependencyManager.promoteEligibleWaitingJobs(now);
        if (!timePromoted.isEmpty()) {
            persistencePort.persistPromotedJobs(timePromoted);
            for (Job promoted : timePromoted) {
                readyQueue.enqueue(promoted, now);
            }
        }

        while (running.get()) {
            if (readyQueue.isEmpty()) {
                break;
            }
            Optional<WorkerPool.WorkerSlot> slotOpt = workerPool.tryAcquireSlot();
            if (slotOpt.isEmpty()) {
                break;
            }
            WorkerPool.WorkerSlot slot = slotOpt.get();
            Optional<Job> nextJobOpt = readyQueue.poll(clock.instant());
            if (nextJobOpt.isEmpty()) {
                workerPool.releaseSlot(slot);
                break;
            }

            Job job = nextJobOpt.get();
            JobHandler handler = handlerRegistry.find(job.getJobType())
                    .orElseGet(() -> missingHandler(job.getJobType()));

            workerPool.tryDispatch(job, slot, handler, this::handleExecutionFinished);
        }
    }

    private void handleExecutionFinished(JobExecutionResult result) {
        Instant finishedAt = result.finishedAt();
        JobStatus status = result.finalAttemptStatus();
        Job job = dependencyManager.findJob(result.jobId()).orElse(null);
        JobExecutionAttempt attempt = job != null ? job.findExecutionAttempt(result.attemptNumber()).orElse(null) : null;

        if (status == JobStatus.WAITING) {
            try {
                if (job != null && attempt != null) {
                    persistencePort.recordExecutionOutcome(job, attempt, List.of());
                }
                Duration execDuration = nonNegativeDuration(result.startedAt(), finishedAt);
                notifyMetricsSafely(() -> {
                    metricsListener.onAttemptFinished(result, execDuration);
                    if (result.timedOut() && job != null) {
                        metricsListener.onJobTimedOut(job, result.attemptNumber());
                    }
                    if (job != null && job.getStatus() != JobStatus.CANCELLED) {
                        metricsListener.onRetryScheduled(job, result.nextRetryAt());
                    }
                });
                if (job != null && job.getStatus() == JobStatus.CANCELLED) {
                    cancelledRunningIds.remove(result.jobId());
                    completeTerminalFuture(result.jobId(), JobStatus.CANCELLED, finishedAt, "Cancelled");
                }
            } catch (RuntimeException persistEx) {
                CompletableFuture<JobExecutionResult> future = completionFutures.get(result.jobId());
                if (future != null) {
                    future.completeExceptionally(persistEx);
                }
                throw persistEx;
            } finally {
                // Automatic retry scheduled: keep completionFuture pending until final resolution
                signalDispatcher();
            }
            return;
        }

        List<Job> affectedDependents = List.of();
        try {
            if (status == JobStatus.COMPLETED) {
                affectedDependents = dependencyManager.onJobCompleted(result.jobId(), finishedAt);
            } else if (status == JobStatus.FAILED) {
                affectedDependents = dependencyManager.onJobFailed(result.jobId(), finishedAt);
            } else if (status == JobStatus.CANCELLED) {
                affectedDependents = dependencyManager.onJobCancelled(result.jobId(), finishedAt);
            }
        } catch (RuntimeException depEx) {
            log.error("In-memory dependency reconciliation failed jobId={} jobStatus={} failureReason={}",
                    result.jobId(), status, depEx.getMessage(), depEx);
        }

        CompletableFuture<JobExecutionResult> future = completionFutures.get(result.jobId());
        try {
            if (job != null && attempt != null) {
                persistencePort.recordExecutionOutcome(job, attempt, affectedDependents);
            }
        } catch (RuntimeException persistEx) {
            if (future != null) {
                future.completeExceptionally(persistEx);
            }
            signalDispatcher();
            throw persistEx;
        }

        Duration execDuration = nonNegativeDuration(result.startedAt(), finishedAt);
        List<Job> cascadedSnapshot = affectedDependents;
        notifyMetricsSafely(() -> {
            metricsListener.onAttemptFinished(result, execDuration);
            if (result.timedOut() && job != null) {
                metricsListener.onJobTimedOut(job, result.attemptNumber());
            }
            if (status == JobStatus.COMPLETED) {
                if (job != null) {
                    metricsListener.onJobCompleted(job, result);
                }
            } else if (status == JobStatus.FAILED) {
                if (job != null) {
                    metricsListener.onJobFailed(job);
                }
                for (Job dependent : cascadedSnapshot) {
                    if (dependent.getStatus() == JobStatus.FAILED) {
                        metricsListener.onJobFailed(dependent);
                    } else if (dependent.getStatus() == JobStatus.CANCELLED) {
                        metricsListener.onJobCancelled(dependent);
                    }
                }
            } else if (status == JobStatus.CANCELLED) {
                if (!cancelledRunningIds.remove(result.jobId()) && job != null) {
                    metricsListener.onJobCancelled(job);
                }
                for (Job dependent : cascadedSnapshot) {
                    if (dependent.getStatus() == JobStatus.CANCELLED) {
                        metricsListener.onJobCancelled(dependent);
                    }
                }
            }
        });

        try {
            if (status == JobStatus.COMPLETED) {
                for (Job dependent : affectedDependents) {
                    if (dependent.getStatus() != JobStatus.READY) {
                        continue;
                    }
                    try {
                        readyQueue.enqueue(dependent, finishedAt);
                    } catch (RuntimeException enqueueEx) {
                        log.error("In-memory enqueue failed for promoted dependent {} after job {} completed",
                                dependent.getId(), result.jobId(), enqueueEx);
                    }
                }
            } else if (status == JobStatus.FAILED) {
                for (Job dependent : affectedDependents) {
                    readyQueue.remove(dependent.getId());
                    completeTerminalFuture(dependent.getId(), dependent.getStatus(), finishedAt,
                            dependent.getLastError().orElse("Upstream job failed"));
                }
            } else if (status == JobStatus.CANCELLED) {
                for (Job dependent : affectedDependents) {
                    readyQueue.remove(dependent.getId());
                    completeTerminalFuture(dependent.getId(), JobStatus.CANCELLED, finishedAt,
                            "Upstream job cancelled");
                }
            }
        } finally {
            if (future != null) {
                future.complete(result);
            }
            signalDispatcher();
        }
    }

    private void completeTerminalFuture(JobId jobId, JobStatus status, Instant timestamp, String reason) {
        CompletableFuture<JobExecutionResult> future = completionFutures.get(jobId);
        if (future != null && !future.isDone()) {
            future.complete(new JobExecutionResult(
                    jobId,
                    1,
                    "dispatcher",
                    status,
                    timestamp,
                    timestamp,
                    false,
                    reason,
                    RetryDecision.NOT_APPLICABLE,
                    null
            ));
        }
    }

    private static JobHandler missingHandler(String jobType) {
        return context -> {
            throw new IllegalStateException("No JobHandler registered for jobType: " + jobType);
        };
    }

    private void signalDispatcher() {
        dispatchLock.lock();
        try {
            wakeRequested = true;
            dispatchCondition.signalAll();
        } finally {
            dispatchLock.unlock();
        }
    }

    private void notifyMetricsSafely(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException ex) {
            log.warn("SchedulerMetricsListener invocation failed failureReason={}", ex.getMessage(), ex);
        }
    }

    private static Duration nonNegativeDuration(Instant start, Instant end) {
        if (start == null || end == null) {
            return Duration.ZERO;
        }
        Duration duration = Duration.between(start, end);
        return duration.isNegative() ? Duration.ZERO : duration;
    }

    private void awaitNextCycle() throws InterruptedException {
        dispatchLock.lock();
        try {
            if (!wakeRequested && running.get()) {
                dispatchCondition.awaitNanos(schedulePollInterval.toNanos());
            }
            wakeRequested = false;
        } finally {
            dispatchLock.unlock();
        }
    }
}
