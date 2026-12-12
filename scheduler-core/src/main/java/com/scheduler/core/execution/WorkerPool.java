package com.scheduler.core.execution;

import com.scheduler.core.exception.JobTimeoutException;
import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobExecutionAttempt;
import com.scheduler.core.model.JobId;
import com.scheduler.core.model.JobStatus;
import com.scheduler.core.model.RetryDecision;
import com.scheduler.core.retry.DefaultFailureClassifier;
import com.scheduler.core.retry.FailureCategory;
import com.scheduler.core.retry.FailureClassifier;
import com.scheduler.core.retry.RetryPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Bounded worker pool backed by a fixed-size {@link ExecutorService} and an
 * {@link ArrayBlockingQueue} of {@link WorkerSlot} permits.
 * <p>
 * Supports per-job execution timeouts (cooperative cancellation + thread interruption),
 * attempt-sequence fencing so stale executions cannot overwrite newer attempts, and
 * retry evaluation via {@link RetryPolicy} and {@link FailureClassifier}.
 * <p>
 * Note on Java concurrency: thread interruption is cooperative. If a handler catches and
 * ignores {@link InterruptedException} or runs uninterruptible blocking/CPU loops without
 * checking {@link JobExecutionContext#isCancellationRequested()}, Java cannot forcibly kill
 * that thread. The pool therefore retains the slot and active-execution fence until the
 * handler returns so another attempt never runs concurrently.
 */
public final class WorkerPool implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(WorkerPool.class);

    private final int workerCount;
    private final Clock clock;
    private final RetryPolicy retryPolicy;
    private final FailureClassifier failureClassifier;
    private final TimeoutScheduler timeoutScheduler;
    private final boolean ownsTimeoutScheduler;
    private final JobPersistencePort persistencePort;
    private final SchedulerMetricsListener metricsListener;
    private final ExecutorService executorService;
    private final BlockingQueue<WorkerSlot> availableSlots;
    private final List<WorkerSlot> allSlots;
    private final ConcurrentMap<JobId, ActiveExecution> activeExecutions = new ConcurrentHashMap<>();
    private final AtomicBoolean shutdown = new AtomicBoolean(false);

    public WorkerPool(int workerCount) {
        this(workerCount, Clock.systemUTC());
    }

    public WorkerPool(int workerCount, Clock clock) {
        this(
                workerCount,
                clock,
                RetryPolicy.noRetries(),
                DefaultFailureClassifier.defaults(),
                new ScheduledExecutorTimeoutScheduler(),
                true
        );
    }

    public WorkerPool(
            int workerCount,
            Clock clock,
            RetryPolicy retryPolicy,
            FailureClassifier failureClassifier,
            TimeoutScheduler timeoutScheduler
    ) {
        this(workerCount, clock, retryPolicy, failureClassifier, timeoutScheduler,
                JobPersistencePort.NO_OP, SchedulerMetricsListener.NO_OP, false);
    }

    public WorkerPool(
            int workerCount,
            Clock clock,
            RetryPolicy retryPolicy,
            FailureClassifier failureClassifier,
            TimeoutScheduler timeoutScheduler,
            JobPersistencePort persistencePort
    ) {
        this(workerCount, clock, retryPolicy, failureClassifier, timeoutScheduler,
                persistencePort, SchedulerMetricsListener.NO_OP, false);
    }

    public WorkerPool(
            int workerCount,
            Clock clock,
            RetryPolicy retryPolicy,
            FailureClassifier failureClassifier,
            TimeoutScheduler timeoutScheduler,
            JobPersistencePort persistencePort,
            SchedulerMetricsListener metricsListener
    ) {
        this(workerCount, clock, retryPolicy, failureClassifier, timeoutScheduler,
                persistencePort, metricsListener, false);
    }

    private WorkerPool(
            int workerCount,
            Clock clock,
            RetryPolicy retryPolicy,
            FailureClassifier failureClassifier,
            TimeoutScheduler timeoutScheduler,
            boolean ownsTimeoutScheduler
    ) {
        this(workerCount, clock, retryPolicy, failureClassifier, timeoutScheduler,
                JobPersistencePort.NO_OP, SchedulerMetricsListener.NO_OP, ownsTimeoutScheduler);
    }

    private WorkerPool(
            int workerCount,
            Clock clock,
            RetryPolicy retryPolicy,
            FailureClassifier failureClassifier,
            TimeoutScheduler timeoutScheduler,
            JobPersistencePort persistencePort,
            SchedulerMetricsListener metricsListener,
            boolean ownsTimeoutScheduler
    ) {
        if (workerCount < 1) {
            throw new IllegalArgumentException("workerCount must be >= 1, got " + workerCount);
        }
        this.workerCount = workerCount;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.retryPolicy = Objects.requireNonNull(retryPolicy, "retryPolicy must not be null");
        this.failureClassifier = Objects.requireNonNull(failureClassifier, "failureClassifier must not be null");
        this.timeoutScheduler = Objects.requireNonNull(timeoutScheduler, "timeoutScheduler must not be null");
        this.persistencePort = Objects.requireNonNull(persistencePort, "persistencePort must not be null");
        this.metricsListener = Objects.requireNonNull(metricsListener, "metricsListener must not be null");
        this.ownsTimeoutScheduler = ownsTimeoutScheduler;
        this.executorService = Executors.newFixedThreadPool(workerCount, namedWorkerThreadFactory());
        this.availableSlots = new ArrayBlockingQueue<>(workerCount);
        List<WorkerSlot> slots = new ArrayList<>(workerCount);
        for (int i = 1; i <= workerCount; i++) {
            WorkerSlot slot = new WorkerSlot("worker-" + i);
            slots.add(slot);
            availableSlots.add(slot);
        }
        this.allSlots = List.copyOf(slots);
    }

    private static ThreadFactory namedWorkerThreadFactory() {
        AtomicInteger threadIndex = new AtomicInteger(1);
        return runnable -> {
            Thread thread = new Thread(runnable, "scheduler-worker-" + threadIndex.getAndIncrement());
            thread.setDaemon(false);
            return thread;
        };
    }

    /**
     * Attempts to lease an idle {@link WorkerSlot} without blocking.
     */
    public Optional<WorkerSlot> tryAcquireSlot() {
        if (shutdown.get()) {
            return Optional.empty();
        }
        return Optional.ofNullable(availableSlots.poll());
    }

    /**
     * Returns an unused {@link WorkerSlot} back to the available pool.
     */
    public void releaseSlot(WorkerSlot slot) {
        Objects.requireNonNull(slot, "slot must not be null");
        slot.markIdle();
        if (!availableSlots.contains(slot)) {
            availableSlots.offer(slot);
        }
    }

    /**
     * Atomically claims {@code job} and submits it onto the leased {@code slot}.
     */
    public Optional<CompletableFuture<JobExecutionResult>> tryDispatch(
            Job job,
            WorkerSlot slot,
            JobHandler handler,
            Consumer<JobExecutionResult> onFinished
    ) {
        Objects.requireNonNull(job, "job must not be null");
        Objects.requireNonNull(slot, "slot must not be null");
        Objects.requireNonNull(handler, "handler must not be null");
        Objects.requireNonNull(onFinished, "onFinished must not be null");

        if (shutdown.get() || activeExecutions.containsKey(job.getId()) || job.getStatus() != JobStatus.READY) {
            releaseSlot(slot);
            return Optional.empty();
        }

        Instant startedAt = clock.instant();
        int attemptNumber = job.getRetryCount() + 1;

        boolean claimedInDb;
        try {
            claimedInDb = persistencePort.tryClaimExecution(job, slot.workerId(), attemptNumber, startedAt);
        } catch (RuntimeException claimFailure) {
            log.error("Database execution claim failed jobId={} attemptNumber={} workerId={} jobStatus={} failureReason={}",
                    job.getId(), attemptNumber, slot.workerId(), job.getStatus(), extractErrorMessage(claimFailure), claimFailure);
            releaseSlot(slot);
            return Optional.empty();
        }
        if (!claimedInDb) {
            log.info("Job claim rejected jobId={} attemptNumber={} workerId={} jobStatus={}",
                    job.getId(), attemptNumber, slot.workerId(), job.getStatus());
            releaseSlot(slot);
            return Optional.empty();
        }

        if (!job.tryStart(startedAt)) {
            // Reconcile if cancelled or state-changed in-memory right after DB claim committed
            Instant now = clock.instant();
            String reason = "In-memory start rejected after durable claim (status=" + job.getStatus() + ")";
            try {
                persistencePort.abortClaimedExecution(job, attemptNumber, startedAt, now, reason);
            } catch (RuntimeException reconcileEx) {
                log.error("Failed to reconcile aborted claim jobId={} attemptNumber={} workerId={} failureReason={}",
                        job.getId(), attemptNumber, slot.workerId(), extractErrorMessage(reconcileEx), reconcileEx);
            }
            releaseSlot(slot);
            return Optional.empty();
        }

        long attemptSequence = job.getExecutionSequence();
        log.info("Job claimed jobId={} attemptNumber={} executionSequence={} workerId={} jobStatus=RUNNING",
                job.getId(), attemptNumber, attemptSequence, slot.workerId());
        Duration queueWait = computeQueueWait(job, startedAt);

        CompletableFuture<JobExecutionResult> completionFuture = new CompletableFuture<>();
        ActiveExecution active = new ActiveExecution(job.getId(), attemptNumber, job.getTimeout());

        // Register BEFORE submitting so concurrent cancelIfRunning sees the active execution
        activeExecutions.put(job.getId(), active);
        if (job.getStatus() == JobStatus.CANCELLED) {
            active.requestUserCancellation();
        }

        slot.markBusy(job.getId(), startedAt);

        TimeoutScheduler.ScheduledTimeout timeoutHandle = null;
        try {
            timeoutHandle = timeoutScheduler.schedule(job.getTimeout(), active::triggerTimeout);
            active.attachTimeoutHandle(timeoutHandle);

            Future<?> submittedFuture = executorService.submit(() ->
                    executeOnWorker(job, slot, handler, startedAt, queueWait, attemptSequence, attemptNumber,
                            active, completionFuture, onFinished));
            active.attachFuture(submittedFuture);
        } catch (RuntimeException submitFailure) {
            if (timeoutHandle != null) {
                timeoutHandle.cancel();
            }
            activeExecutions.remove(job.getId(), active);
            releaseSlot(slot);
            String msg = "Worker pool rejected execution: " + submitFailure.getMessage();
            Instant now = clock.instant();
            JobExecutionAttempt attempt = new JobExecutionAttempt(
                    attemptNumber,
                    attemptNumber > 1,
                    slot.workerId(),
                    startedAt,
                    now,
                    JobStatus.FAILED,
                    false,
                    msg,
                    RetryDecision.NON_RETRYABLE_ERROR,
                    null
            );
            job.failIfAttempt(attemptSequence, now, msg, attempt);
            completionFuture.completeExceptionally(submitFailure);
            throw submitFailure;
        }

        return Optional.of(completionFuture);
    }

    private void executeOnWorker(
            Job job,
            WorkerSlot slot,
            JobHandler handler,
            Instant startedAt,
            Duration queueWait,
            long attemptSequence,
            int attemptNumber,
            ActiveExecution active,
            CompletableFuture<JobExecutionResult> completionFuture,
            Consumer<JobExecutionResult> onFinished
    ) {
        active.attachWorkerThread(Thread.currentThread());
        log.info("Execution started jobId={} attemptNumber={} executionSequence={} workerId={} jobStatus=RUNNING",
                job.getId(), attemptNumber, attemptSequence, slot.workerId());
        notifyListenerSafely(() -> metricsListener.onExecutionStarted(job, attemptNumber, queueWait));
        JobExecutionContext context = new JobExecutionContext(
                job.getId(),
                job.getName(),
                job.getJobType(),
                job.getPayload(),
                attemptNumber,
                active.cancellationRequested
        );

        JobStatus finalStatus = JobStatus.FAILED;
        String errorMessage = null;
        RetryDecision retryDecision = RetryDecision.NOT_APPLICABLE;
        Instant nextRetryAt = null;
        boolean timedOutOutcome = false;

        try {
            Throwable thrown = null;
            if (!active.isCancellationOrTimeoutRequested() && job.getStatus() != JobStatus.CANCELLED) {
                try {
                    handler.execute(context);
                } catch (Throwable ex) {
                    thrown = ex;
                }
            }

            // Clear interrupt status before downstream state transitions & callbacks
            boolean wasInterrupted = Thread.interrupted();
            active.cancelTimeoutTimer();
            Instant finishedAt = clock.instant();

            if (active.userCancelled.get()
                    || job.getStatus() == JobStatus.CANCELLED
                    || thrown instanceof CancellationException) {
                finalStatus = JobStatus.CANCELLED;
                errorMessage = "Cancelled";
                retryDecision = RetryDecision.NOT_APPLICABLE;
                JobExecutionAttempt attempt = new JobExecutionAttempt(
                        attemptNumber,
                        attemptNumber > 1,
                        slot.workerId(),
                        startedAt,
                        finishedAt,
                        JobStatus.CANCELLED,
                        false,
                        errorMessage,
                        RetryDecision.NOT_APPLICABLE,
                        null
                );
                job.recordCancelledAttemptIfMatches(attemptSequence, finishedAt, errorMessage, attempt);
                slot.incrementCancelled();
                log.info("Job cancelled jobId={} attemptNumber={} executionSequence={} workerId={} jobStatus=CANCELLED executionDuration={} failureReason={}",
                        job.getId(), attemptNumber, attemptSequence, slot.workerId(),
                        nonNegativeDuration(startedAt, finishedAt), errorMessage);
            } else if (active.timedOut.get()) {
                timedOutOutcome = true;
                JobTimeoutException timeoutException = new JobTimeoutException(job.getId(), job.getTimeout());
                OutcomeResolution resolution = resolveFailureOutcome(
                        job, slot, startedAt, finishedAt, attemptSequence, attemptNumber, timeoutException, true);
                finalStatus = resolution.status();
                errorMessage = resolution.errorMessage();
                retryDecision = resolution.retryDecision();
                nextRetryAt = resolution.nextRetryAt();
            } else if (thrown != null || wasInterrupted) {
                Throwable failure = thrown != null
                        ? thrown
                        : new InterruptedException("Worker interrupted unexpectedly");
                OutcomeResolution resolution = resolveFailureOutcome(
                        job, slot, startedAt, finishedAt, attemptSequence, attemptNumber, failure, false);
                finalStatus = resolution.status();
                errorMessage = resolution.errorMessage();
                retryDecision = resolution.retryDecision();
                nextRetryAt = resolution.nextRetryAt();
            } else if (active.claimNormalCompletion()) {
                JobExecutionAttempt attempt = new JobExecutionAttempt(
                        attemptNumber,
                        attemptNumber > 1,
                        slot.workerId(),
                        startedAt,
                        finishedAt,
                        JobStatus.COMPLETED,
                        false,
                        null,
                        RetryDecision.NOT_APPLICABLE,
                        null
                );
                if (job.completeIfAttempt(attemptSequence, finishedAt, attempt)) {
                    slot.incrementCompleted();
                    finalStatus = JobStatus.COMPLETED;
                    Duration execDuration = nonNegativeDuration(startedAt, finishedAt);
                    log.info("Execution completed jobId={} attemptNumber={} executionSequence={} workerId={} jobStatus=COMPLETED executionDuration={}",
                            job.getId(), attemptNumber, attemptSequence, slot.workerId(), execDuration);
                } else {
                    // Concurrently cancelled between check and job lock
                    finalStatus = JobStatus.CANCELLED;
                    errorMessage = "Cancelled";
                    JobExecutionAttempt cancelAttempt = new JobExecutionAttempt(
                            attemptNumber,
                            attemptNumber > 1,
                            slot.workerId(),
                            startedAt,
                            finishedAt,
                            JobStatus.CANCELLED,
                            false,
                            errorMessage,
                            RetryDecision.NOT_APPLICABLE,
                            null
                    );
                    job.recordCancelledAttemptIfMatches(attemptSequence, finishedAt, errorMessage, cancelAttempt);
                    slot.incrementCancelled();
                }
            } else {
                // Timeout claimed outcome right as handler returned
                timedOutOutcome = active.timedOut.get();
                Throwable failure = timedOutOutcome
                        ? new JobTimeoutException(job.getId(), job.getTimeout())
                        : new IllegalStateException("Execution aborted");
                OutcomeResolution resolution = resolveFailureOutcome(
                        job, slot, startedAt, finishedAt, attemptSequence, attemptNumber, failure, timedOutOutcome);
                finalStatus = resolution.status();
                errorMessage = resolution.errorMessage();
                retryDecision = resolution.retryDecision();
                nextRetryAt = resolution.nextRetryAt();
            }
        } finally {
            Instant finishedAt = clock.instant();
            activeExecutions.remove(job.getId(), active);
            releaseSlot(slot);
            JobExecutionResult result = new JobExecutionResult(
                    job.getId(),
                    attemptNumber,
                    slot.workerId(),
                    finalStatus,
                    startedAt,
                    finishedAt,
                    timedOutOutcome,
                    errorMessage,
                    retryDecision,
                    nextRetryAt
            );
            try {
                onFinished.accept(result);
            } catch (RuntimeException callbackEx) {
                log.error("Post-execution callback failed for job {}", job.getId(), callbackEx);
            }
            completionFuture.complete(result);
        }
    }

    private OutcomeResolution resolveFailureOutcome(
            Job job,
            WorkerSlot slot,
            Instant startedAt,
            Instant finishedAt,
            long attemptSequence,
            int attemptNumber,
            Throwable failure,
            boolean timedOut
    ) {
        String errorMessage = extractErrorMessage(failure);
        FailureCategory category = failureClassifier.classify(failure);
        RetryPolicy.RetryPlan plan = retryPolicy.evaluate(
                job.getRetryCount(), job.getMaxRetries(), category, finishedAt);

        if (plan.shouldRetry()) {
            JobExecutionAttempt attempt = new JobExecutionAttempt(
                    attemptNumber,
                    attemptNumber > 1,
                    slot.workerId(),
                    startedAt,
                    finishedAt,
                    JobStatus.WAITING,
                    timedOut,
                    errorMessage,
                    RetryDecision.SCHEDULED_RETRY,
                    plan.nextRetryAt()
            );
            if (job.scheduleAutomaticRetryIfAttempt(
                    attemptSequence, plan.nextRetryAt(), finishedAt, errorMessage, attempt)) {
                slot.incrementFailed();
                Duration execDuration = nonNegativeDuration(startedAt, finishedAt);
                log.warn("Retry scheduled jobId={} attemptNumber={} executionSequence={} workerId={} jobStatus=WAITING executionDuration={} nextRetryAt={} failureReason={}",
                        job.getId(), attemptNumber, attemptSequence, slot.workerId(), execDuration, plan.nextRetryAt(), errorMessage);
                return new OutcomeResolution(
                        JobStatus.WAITING, errorMessage, RetryDecision.SCHEDULED_RETRY, plan.nextRetryAt());
            }
        }

        RetryDecision terminalDecision = plan.decision() == RetryDecision.SCHEDULED_RETRY
                ? RetryDecision.EXHAUSTED_RETRIES
                : plan.decision();
        JobExecutionAttempt attempt = new JobExecutionAttempt(
                attemptNumber,
                attemptNumber > 1,
                slot.workerId(),
                startedAt,
                finishedAt,
                JobStatus.FAILED,
                timedOut,
                errorMessage,
                terminalDecision,
                null
        );
        if (job.failIfAttempt(attemptSequence, finishedAt, errorMessage, attempt)) {
            slot.incrementFailed();
            Duration execDuration = nonNegativeDuration(startedAt, finishedAt);
            log.warn("Execution failed jobId={} attemptNumber={} executionSequence={} workerId={} jobStatus=FAILED executionDuration={} retryDecision={} failureReason={}",
                    job.getId(), attemptNumber, attemptSequence, slot.workerId(), execDuration, terminalDecision, errorMessage);
            return new OutcomeResolution(JobStatus.FAILED, errorMessage, terminalDecision, null);
        }

        // Job was concurrently cancelled while resolving failure
        JobExecutionAttempt cancelAttempt = new JobExecutionAttempt(
                attemptNumber,
                attemptNumber > 1,
                slot.workerId(),
                startedAt,
                finishedAt,
                JobStatus.CANCELLED,
                timedOut,
                "Cancelled",
                RetryDecision.NOT_APPLICABLE,
                null
        );
        job.recordCancelledAttemptIfMatches(attemptSequence, finishedAt, "Cancelled", cancelAttempt);
        slot.incrementCancelled();
        return new OutcomeResolution(JobStatus.CANCELLED, "Cancelled", RetryDecision.NOT_APPLICABLE, null);
    }

    private static Duration computeQueueWait(Job job, Instant startedAt) {
        Instant origin = job.getScheduledAt().isAfter(job.getSubmittedAt())
                ? job.getScheduledAt()
                : job.getSubmittedAt();
        return nonNegativeDuration(origin, startedAt);
    }

    private static Duration nonNegativeDuration(Instant start, Instant end) {
        Duration duration = Duration.between(start, end);
        return duration.isNegative() ? Duration.ZERO : duration;
    }

    private static void notifyListenerSafely(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException listenerEx) {
            log.warn("SchedulerMetricsListener callback threw unexpected exception", listenerEx);
        }
    }

    private static String extractErrorMessage(Throwable failure) {
        if (failure == null) {
            return "Execution failed";
        }
        String msg = failure.getMessage();
        return (msg != null && !msg.isBlank()) ? msg : failure.getClass().getSimpleName();
    }

    /**
     * Signals cooperative cancellation and interrupts the worker thread if {@code jobId}
     * is currently executing.
     */
    public boolean cancelIfRunning(JobId jobId) {
        Objects.requireNonNull(jobId, "jobId must not be null");
        ActiveExecution active = activeExecutions.get(jobId);
        if (active == null) {
            return false;
        }
        active.requestUserCancellation();
        return true;
    }

    public boolean isJobActive(JobId jobId) {
        Objects.requireNonNull(jobId, "jobId must not be null");
        return activeExecutions.containsKey(jobId);
    }

    public int workerCount() {
        return workerCount;
    }

    public int availableWorkerCount() {
        return availableSlots.size();
    }

    public int activeWorkerCount() {
        return activeExecutions.size();
    }

    public List<WorkerSnapshot> snapshots() {
        return allSlots.stream().map(WorkerSlot::snapshot).toList();
    }

    public boolean isShutdown() {
        return shutdown.get();
    }

    public boolean shutdownAndAwait(Duration timeout) throws InterruptedException {
        shutdown.set(true);
        executorService.shutdown();
        boolean terminated = executorService.awaitTermination(timeout.toMillis(), TimeUnit.MILLISECONDS);
        if (ownsTimeoutScheduler) {
            timeoutScheduler.close();
        }
        return terminated;
    }

    public void shutdownNow() {
        shutdown.set(true);
        activeExecutions.values().forEach(ActiveExecution::requestUserCancellation);
        executorService.shutdownNow();
        if (ownsTimeoutScheduler) {
            timeoutScheduler.close();
        }
    }

    @Override
    public void close() {
        shutdown.set(true);
        executorService.shutdown();
        try {
            if (!executorService.awaitTermination(5, TimeUnit.SECONDS)) {
                shutdownNow();
            } else if (ownsTimeoutScheduler) {
                timeoutScheduler.close();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            shutdownNow();
        }
    }

    private record OutcomeResolution(
            JobStatus status,
            String errorMessage,
            RetryDecision retryDecision,
            Instant nextRetryAt
    ) {
    }

    /**
     * Represents one logical worker slot mapped 1-to-1 with pool concurrency capacity.
     */
    public static final class WorkerSlot {
        private final String workerId;
        private volatile WorkerState state = WorkerState.IDLE;
        private volatile JobId currentJobId;
        private volatile Instant busySince;
        private final AtomicLong completedCount = new AtomicLong();
        private final AtomicLong failedCount = new AtomicLong();
        private final AtomicLong cancelledCount = new AtomicLong();

        private WorkerSlot(String workerId) {
            this.workerId = workerId;
        }

        public String workerId() {
            return workerId;
        }

        private synchronized void markBusy(JobId jobId, Instant since) {
            this.state = WorkerState.BUSY;
            this.currentJobId = jobId;
            this.busySince = since;
        }

        private synchronized void markIdle() {
            this.state = WorkerState.IDLE;
            this.currentJobId = null;
            this.busySince = null;
        }

        private void incrementCompleted() {
            completedCount.incrementAndGet();
        }

        private void incrementFailed() {
            failedCount.incrementAndGet();
        }

        private void incrementCancelled() {
            cancelledCount.incrementAndGet();
        }

        public synchronized WorkerSnapshot snapshot() {
            return new WorkerSnapshot(
                    workerId,
                    state,
                    currentJobId,
                    busySince,
                    completedCount.get(),
                    failedCount.get(),
                    cancelledCount.get()
            );
        }
    }

    private static final class ActiveExecution {
        private final JobId jobId;
        private final int attemptNumber;
        private final Duration timeout;
        private final AtomicBoolean outcomeClaimed = new AtomicBoolean(false);
        private final AtomicBoolean userCancelled = new AtomicBoolean(false);
        private final AtomicBoolean timedOut = new AtomicBoolean(false);
        private final AtomicBoolean cancellationRequested = new AtomicBoolean(false);
        private volatile Future<?> future;
        private volatile Thread workerThread;
        private volatile TimeoutScheduler.ScheduledTimeout timeoutHandle;

        private ActiveExecution(JobId jobId, int attemptNumber, Duration timeout) {
            this.jobId = jobId;
            this.attemptNumber = attemptNumber;
            this.timeout = timeout;
        }

        private void attachFuture(Future<?> future) {
            this.future = future;
            if (cancellationRequested.get()) {
                future.cancel(true);
            }
        }

        private void attachWorkerThread(Thread workerThread) {
            this.workerThread = workerThread;
            if (cancellationRequested.get()) {
                workerThread.interrupt();
            }
        }

        private void attachTimeoutHandle(TimeoutScheduler.ScheduledTimeout timeoutHandle) {
            this.timeoutHandle = timeoutHandle;
            if (outcomeClaimed.get()) {
                timeoutHandle.cancel();
            }
        }

        private void cancelTimeoutTimer() {
            TimeoutScheduler.ScheduledTimeout handle = this.timeoutHandle;
            if (handle != null) {
                handle.cancel();
            }
        }

        private boolean claimNormalCompletion() {
            return outcomeClaimed.compareAndSet(false, true);
        }

        private boolean isCancellationOrTimeoutRequested() {
            return cancellationRequested.get();
        }

        private void triggerTimeout() {
            if (!outcomeClaimed.compareAndSet(false, true)) {
                return;
            }
            timedOut.set(true);
            cancellationRequested.set(true);
            interruptWorker();
            log.warn("Job timed out jobId={} attemptNumber={} jobStatus=RUNNING failureReason=Execution exceeded timeout ({})",
                    jobId, attemptNumber, timeout);
        }

        private void requestUserCancellation() {
            userCancelled.set(true);
            outcomeClaimed.compareAndSet(false, true);
            cancellationRequested.set(true);
            cancelTimeoutTimer();
            interruptWorker();
            log.debug("Signalled cancellation for active execution of job {}", jobId);
        }

        private void interruptWorker() {
            Future<?> f = this.future;
            if (f != null) {
                f.cancel(true);
            }
            Thread t = this.workerThread;
            if (t != null) {
                t.interrupt();
            }
        }
    }
}
