package com.scheduler.core.execution;

import com.scheduler.core.dependency.DependencyFailurePolicy;
import com.scheduler.core.dependency.DependencyManager;
import com.scheduler.core.exception.NonRetryableJobException;
import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobExecutionAttempt;
import com.scheduler.core.model.JobStatus;
import com.scheduler.core.model.RetryDecision;
import com.scheduler.core.policy.FcfsSchedulingPolicy;
import com.scheduler.core.retry.DefaultFailureClassifier;
import com.scheduler.core.retry.ExponentialBackoffRetryPolicy;
import com.scheduler.core.retry.RetryPolicy;
import com.scheduler.core.testutil.ControllableTimeoutScheduler;
import com.scheduler.core.testutil.MutableClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class RetryAndTimeoutExecutionTest {

    private static final Instant T0 = Instant.parse("2026-01-01T10:00:00Z");

    private static void awaitCondition(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadlineNanos) {
                throw new AssertionError("Timed out waiting for condition");
            }
            Thread.sleep(5);
        }
    }

    @Test
    void successfulExecutionShouldRecordSingleNonRetryAttempt() throws Exception {
        MutableClock clock = new MutableClock(T0);
        ControllableTimeoutScheduler timeoutScheduler = new ControllableTimeoutScheduler();
        JobHandlerRegistry registry = new JobHandlerRegistry();
        registry.register("OK", ctx -> assertThat(ctx.attemptNumber()).isEqualTo(1));

        try (JobExecutionEngine engine = new JobExecutionEngine(
                new DependencyManager(),
                new FcfsSchedulingPolicy(),
                1,
                registry,
                clock,
                Duration.ofMillis(10),
                ExponentialBackoffRetryPolicy.defaults(),
                DefaultFailureClassifier.defaults(),
                timeoutScheduler
        )) {
            engine.start();
            Job job = Job.builder("success-job", "OK").submittedAt(T0).maxRetries(3).build();
            JobExecutionResult result = engine.submit(job).get(3, TimeUnit.SECONDS);

            assertThat(result.finalAttemptStatus()).isEqualTo(JobStatus.COMPLETED);
            assertThat(result.attemptNumber()).isEqualTo(1);
            assertThat(job.getRetryCount()).isZero();
            assertThat(timeoutScheduler.latestTask().isCancelled()).isTrue();

            List<JobExecutionAttempt> attempts = engine.executionHistory(job.getId());
            assertThat(attempts).hasSize(1);
            JobExecutionAttempt attempt = attempts.getFirst();
            assertThat(attempt.attemptNumber()).isEqualTo(1);
            assertThat(attempt.retry()).isFalse();
            assertThat(attempt.outcomeStatus()).isEqualTo(JobStatus.COMPLETED);
            assertThat(attempt.retryDecision()).isEqualTo(RetryDecision.NOT_APPLICABLE);
            assertThat(attempt.nextRetryAt()).isNull();
            assertThat(engine.availableWorkerCount()).isEqualTo(1);
        }
    }

    @Test
    void shouldRetryAfterTransientFailureUsingDeterministicClockAndReleaseDependentsOnlyOnSuccess() throws Exception {
        MutableClock clock = new MutableClock(T0);
        ControllableTimeoutScheduler timeoutScheduler = new ControllableTimeoutScheduler();
        JobHandlerRegistry registry = new JobHandlerRegistry();

        AtomicInteger attemptsSeen = new AtomicInteger();
        CountDownLatch attempt1Done = new CountDownLatch(1);
        registry.register("FLAKY", ctx -> {
            int attempt = attemptsSeen.incrementAndGet();
            if (attempt == 1) {
                attempt1Done.countDown();
                throw new IllegalStateException("Transient 503");
            }
        });
        registry.register("DOWNSTREAM", ctx -> {
        });

        RetryPolicy retryPolicy = ExponentialBackoffRetryPolicy.builder()
                .initialDelay(Duration.ofSeconds(10))
                .maxDelay(Duration.ofSeconds(60))
                .multiplier(2.0)
                .jitterFactor(0.0)
                .build();

        try (JobExecutionEngine engine = new JobExecutionEngine(
                new DependencyManager(DependencyFailurePolicy.FAIL_CASCADE),
                new FcfsSchedulingPolicy(),
                1,
                registry,
                clock,
                Duration.ofMillis(10),
                retryPolicy,
                DefaultFailureClassifier.defaults(),
                timeoutScheduler
        )) {
            engine.start();

            Job flaky = Job.builder("flaky", "FLAKY").submittedAt(T0).maxRetries(2).build();
            Job downstream = Job.builder("downstream", "DOWNSTREAM")
                    .submittedAt(T0)
                    .addDependency(flaky.getId())
                    .build();

            List<CompletableFuture<JobExecutionResult>> futures = engine.submitBatch(List.of(flaky, downstream));
            assertThat(attempt1Done.await(3, TimeUnit.SECONDS)).isTrue();
            awaitCondition(() -> flaky.getStatus() == JobStatus.WAITING && engine.availableWorkerCount() == 1);

            assertThat(flaky.getScheduledAt()).isEqualTo(T0.plusSeconds(10));
            assertThat(downstream.getStatus()).isEqualTo(JobStatus.WAITING);
            assertThat(futures.get(0).isDone()).isFalse();

            // Advance 9s: not yet eligible
            clock.advanceBy(Duration.ofSeconds(9));
            engine.triggerScheduleCheck();
            Thread.sleep(25);
            assertThat(attemptsSeen.get()).isEqualTo(1);
            assertThat(flaky.getStatus()).isEqualTo(JobStatus.WAITING);

            // Advance remaining 1s -> promoted and succeeds on retry #1 (attempt #2)
            clock.advanceBy(Duration.ofSeconds(1));
            engine.triggerScheduleCheck();

            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).get(3, TimeUnit.SECONDS);
            assertThat(flaky.getStatus()).isEqualTo(JobStatus.COMPLETED);
            assertThat(downstream.getStatus()).isEqualTo(JobStatus.COMPLETED);
            assertThat(flaky.getRetryCount()).isEqualTo(1);

            List<JobExecutionAttempt> history = engine.executionHistory(flaky.getId());
            assertThat(history).hasSize(2);
            assertThat(history.get(0).attemptNumber()).isEqualTo(1);
            assertThat(history.get(0).retry()).isFalse();
            assertThat(history.get(0).outcomeStatus()).isEqualTo(JobStatus.WAITING);
            assertThat(history.get(0).retryDecision()).isEqualTo(RetryDecision.SCHEDULED_RETRY);
            assertThat(history.get(0).nextRetryAt()).isEqualTo(T0.plusSeconds(10));
            assertThat(history.get(0).failureReason()).contains("Transient 503");

            assertThat(history.get(1).attemptNumber()).isEqualTo(2);
            assertThat(history.get(1).retry()).isTrue();
            assertThat(history.get(1).outcomeStatus()).isEqualTo(JobStatus.COMPLETED);
            assertThat(history.get(1).retryDecision()).isEqualTo(RetryDecision.NOT_APPLICABLE);
            assertThat(engine.availableWorkerCount()).isEqualTo(1);
        }
    }

    @Test
    void shouldFailAndCascadeAfterMaxRetriesExhausted() throws Exception {
        MutableClock clock = new MutableClock(T0);
        ControllableTimeoutScheduler timeoutScheduler = new ControllableTimeoutScheduler();
        JobHandlerRegistry registry = new JobHandlerRegistry();
        AtomicInteger callCount = new AtomicInteger();

        registry.register("ALWAYS_FAIL", ctx -> {
            callCount.incrementAndGet();
            throw new RuntimeException("Persistent outage");
        });
        registry.register("CHILD", ctx -> {
        });

        RetryPolicy retryPolicy = ExponentialBackoffRetryPolicy.builder()
                .initialDelay(Duration.ofSeconds(5))
                .maxDelay(Duration.ofSeconds(30))
                .multiplier(2.0)
                .build();

        try (JobExecutionEngine engine = new JobExecutionEngine(
                new DependencyManager(DependencyFailurePolicy.FAIL_CASCADE),
                new FcfsSchedulingPolicy(),
                1,
                registry,
                clock,
                Duration.ofMillis(10),
                retryPolicy,
                DefaultFailureClassifier.defaults(),
                timeoutScheduler
        )) {
            engine.start();

            Job root = Job.builder("always-fail", "ALWAYS_FAIL").submittedAt(T0).maxRetries(2).build();
            Job child = Job.builder("child", "CHILD").submittedAt(T0).addDependency(root.getId()).build();
            List<CompletableFuture<JobExecutionResult>> futures = engine.submitBatch(List.of(root, child));

            // Wait for attempt 1 -> retry 1 scheduled at T0 + 5s
            awaitCondition(() -> callCount.get() == 1 && root.getStatus() == JobStatus.WAITING);
            clock.advanceBy(Duration.ofSeconds(5));
            engine.triggerScheduleCheck();

            // Wait for attempt 2 -> retry 2 scheduled at T0 + 5s + 10s
            awaitCondition(() -> callCount.get() == 2 && root.getStatus() == JobStatus.WAITING);
            clock.advanceBy(Duration.ofSeconds(10));
            engine.triggerScheduleCheck();

            // Attempt 3 exhausts maxRetries=2 -> FAILED & child cascades to FAILED
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).get(3, TimeUnit.SECONDS);
            assertThat(callCount.get()).isEqualTo(3);
            assertThat(root.getStatus()).isEqualTo(JobStatus.FAILED);
            assertThat(child.getStatus()).isEqualTo(JobStatus.FAILED);

            List<JobExecutionAttempt> history = engine.executionHistory(root.getId());
            assertThat(history).hasSize(3);
            assertThat(history.get(2).attemptNumber()).isEqualTo(3);
            assertThat(history.get(2).retry()).isTrue();
            assertThat(history.get(2).retryDecision()).isEqualTo(RetryDecision.EXHAUSTED_RETRIES);
            assertThat(history.get(2).nextRetryAt()).isNull();
            assertThat(engine.availableWorkerCount()).isEqualTo(1);
        }
    }

    @Test
    void nonRetryableExceptionShouldFailImmediatelyWithoutRetrying() throws Exception {
        MutableClock clock = new MutableClock(T0);
        ControllableTimeoutScheduler timeoutScheduler = new ControllableTimeoutScheduler();
        JobHandlerRegistry registry = new JobHandlerRegistry();
        AtomicInteger callCount = new AtomicInteger();

        registry.register("INVALID_INPUT", ctx -> {
            callCount.incrementAndGet();
            throw new NonRetryableJobException("Malformed JSON payload");
        });

        try (JobExecutionEngine engine = new JobExecutionEngine(
                new DependencyManager(),
                new FcfsSchedulingPolicy(),
                1,
                registry,
                clock,
                Duration.ofMillis(10),
                ExponentialBackoffRetryPolicy.defaults(),
                DefaultFailureClassifier.defaults(),
                timeoutScheduler
        )) {
            engine.start();

            Job job = Job.builder("bad-payload", "INVALID_INPUT").submittedAt(T0).maxRetries(5).build();
            JobExecutionResult result = engine.submit(job).get(3, TimeUnit.SECONDS);

            assertThat(callCount.get()).isEqualTo(1);
            assertThat(result.finalAttemptStatus()).isEqualTo(JobStatus.FAILED);
            assertThat(result.retryDecision()).isEqualTo(RetryDecision.NON_RETRYABLE_ERROR);
            assertThat(job.getStatus()).isEqualTo(JobStatus.FAILED);
            assertThat(job.getRetryCount()).isZero();
            assertThat(engine.executionHistory(job.getId())).hasSize(1);
            assertThat(engine.availableWorkerCount()).isEqualTo(1);
        }
    }

    @Test
    void timeoutShouldInterruptCooperativeHandlerAndRetryThenSucceed() throws Exception {
        MutableClock clock = new MutableClock(T0);
        ControllableTimeoutScheduler timeoutScheduler = new ControllableTimeoutScheduler();
        JobHandlerRegistry registry = new JobHandlerRegistry();

        AtomicInteger attemptCounter = new AtomicInteger();
        CountDownLatch attempt1Entered = new CountDownLatch(1);
        registry.register("SLOW_ONCE", ctx -> {
            int attempt = attemptCounter.incrementAndGet();
            if (attempt == 1) {
                attempt1Entered.countDown();
                while (true) {
                    ctx.throwIfCancelled();
                    Thread.sleep(20);
                }
            }
        });

        RetryPolicy retryPolicy = ExponentialBackoffRetryPolicy.builder()
                .initialDelay(Duration.ofSeconds(2))
                .maxDelay(Duration.ofSeconds(10))
                .build();

        try (JobExecutionEngine engine = new JobExecutionEngine(
                new DependencyManager(),
                new FcfsSchedulingPolicy(),
                1,
                registry,
                clock,
                Duration.ofMillis(10),
                retryPolicy,
                DefaultFailureClassifier.defaults(),
                timeoutScheduler
        )) {
            engine.start();

            Job job = Job.builder("slow-once", "SLOW_ONCE")
                    .submittedAt(T0)
                    .timeout(Duration.ofSeconds(1))
                    .maxRetries(1)
                    .build();

            CompletableFuture<JobExecutionResult> future = engine.submit(job);
            assertThat(attempt1Entered.await(3, TimeUnit.SECONDS)).isTrue();
            awaitCondition(() -> timeoutScheduler.scheduledCount() == 1);

            // Fire timeout deterministically
            timeoutScheduler.latestTask().fireIfActive();

            awaitCondition(() -> job.getStatus() == JobStatus.WAITING && engine.availableWorkerCount() == 1);
            clock.advanceBy(Duration.ofSeconds(2));
            engine.triggerScheduleCheck();

            JobExecutionResult finalResult = future.get(3, TimeUnit.SECONDS);
            assertThat(finalResult.finalAttemptStatus()).isEqualTo(JobStatus.COMPLETED);
            assertThat(attemptCounter.get()).isEqualTo(2);

            List<JobExecutionAttempt> history = engine.executionHistory(job.getId());
            assertThat(history).hasSize(2);
            assertThat(history.get(0).timedOut()).isTrue();
            assertThat(history.get(0).retryDecision()).isEqualTo(RetryDecision.SCHEDULED_RETRY);
            assertThat(history.get(1).timedOut()).isFalse();
            assertThat(history.get(1).outcomeStatus()).isEqualTo(JobStatus.COMPLETED);
            assertThat(engine.availableWorkerCount()).isEqualTo(1);
        }
    }

    @Test
    void completionBeforeTimeoutWinsRaceAndLateTimeoutIsIgnored() throws Exception {
        MutableClock clock = new MutableClock(T0);
        ControllableTimeoutScheduler timeoutScheduler = new ControllableTimeoutScheduler();
        try (WorkerPool pool = new WorkerPool(
                1, clock, ExponentialBackoffRetryPolicy.defaults(), DefaultFailureClassifier.defaults(), timeoutScheduler)) {

            Job job = Job.builder("fast-job", "FAST")
                    .submittedAt(T0)
                    .timeout(Duration.ofSeconds(1))
                    .maxRetries(2)
                    .build();
            job.promoteToReady(T0, true, "Ready");

            WorkerPool.WorkerSlot slot = pool.tryAcquireSlot().orElseThrow();
            CompletableFuture<JobExecutionResult> future = pool.tryDispatch(
                    job,
                    slot,
                    ctx -> {
                        // Completes immediately
                    },
                    r -> {
                    }
            ).orElseThrow();

            JobExecutionResult result = future.get(3, TimeUnit.SECONDS);
            assertThat(result.finalAttemptStatus()).isEqualTo(JobStatus.COMPLETED);
            assertThat(result.timedOut()).isFalse();

            // Simulate late timeout firing concurrently after completion
            timeoutScheduler.latestTask().forceFire();

            assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
            assertThat(job.getRetryCount()).isZero();
            assertThat(job.getExecutionAttempts()).hasSize(1);
            assertThat(job.getExecutionAttempts().getFirst().timedOut()).isFalse();
            assertThat(pool.availableWorkerCount()).isEqualTo(1);
        }
    }

    @Test
    void timeoutWinningRaceRightBeforeNormalReturnShouldStillRecordTimeout() throws Exception {
        MutableClock clock = new MutableClock(T0);
        ControllableTimeoutScheduler timeoutScheduler = new ControllableTimeoutScheduler();
        try (WorkerPool pool = new WorkerPool(
                1, clock, RetryPolicy.noRetries(), DefaultFailureClassifier.defaults(), timeoutScheduler)) {

            Job job = Job.builder("borderline", "BORDERLINE")
                    .submittedAt(T0)
                    .timeout(Duration.ofSeconds(1))
                    .build();
            job.promoteToReady(T0, true, "Ready");

            CountDownLatch inHandler = new CountDownLatch(1);
            CountDownLatch allowReturn = new CountDownLatch(1);

            WorkerPool.WorkerSlot slot = pool.tryAcquireSlot().orElseThrow();
            CompletableFuture<JobExecutionResult> future = pool.tryDispatch(
                    job,
                    slot,
                    ctx -> {
                        inHandler.countDown();
                        // Deliberately wait ignoring interrupt once, then return normally without throwing
                        boolean released = false;
                        while (!released) {
                            try {
                                allowReturn.await(3, TimeUnit.SECONDS);
                                released = true;
                            } catch (InterruptedException ignored) {
                                // Handler returns normally on next loop check once allowReturn releases
                                if (allowReturn.getCount() == 0) {
                                    released = true;
                                }
                            }
                        }
                    },
                    r -> {
                    }
            ).orElseThrow();

            assertThat(inHandler.await(3, TimeUnit.SECONDS)).isTrue();
            timeoutScheduler.latestTask().fireIfActive();
            allowReturn.countDown();

            JobExecutionResult result = future.get(3, TimeUnit.SECONDS);
            assertThat(result.finalAttemptStatus()).isEqualTo(JobStatus.FAILED);
            assertThat(result.timedOut()).isTrue();
            assertThat(job.getStatus()).isEqualTo(JobStatus.FAILED);
            assertThat(job.getExecutionAttempts()).hasSize(1);
            assertThat(job.getExecutionAttempts().getFirst().timedOut()).isTrue();
            assertThat(pool.availableWorkerCount()).isEqualTo(1);
        }
    }

    @Test
    void uncooperativeTimedOutAttemptShouldNotAllowConcurrentRetryExecution() throws Exception {
        MutableClock clock = new MutableClock(T0);
        ControllableTimeoutScheduler timeoutScheduler = new ControllableTimeoutScheduler();
        JobHandlerRegistry registry = new JobHandlerRegistry();

        CountDownLatch attempt1Running = new CountDownLatch(1);
        CountDownLatch releaseUncooperativeAttempt1 = new CountDownLatch(1);
        AtomicInteger activeConcurrentAttempts = new AtomicInteger();
        AtomicInteger maxConcurrentAttempts = new AtomicInteger();
        AtomicInteger totalRuns = new AtomicInteger();

        registry.register("UNCOOPERATIVE", ctx -> {
            int run = totalRuns.incrementAndGet();
            int cur = activeConcurrentAttempts.incrementAndGet();
            maxConcurrentAttempts.accumulateAndGet(cur, Math::max);
            try {
                if (run == 1) {
                    attempt1Running.countDown();
                    // Ignore interrupts until test explicitly releases attempt 1
                    while (releaseUncooperativeAttempt1.getCount() > 0) {
                        try {
                            releaseUncooperativeAttempt1.await(50, TimeUnit.MILLISECONDS);
                        } catch (InterruptedException ignored) {
                        }
                    }
                }
            } finally {
                activeConcurrentAttempts.decrementAndGet();
            }
        });

        RetryPolicy zeroDelayRetry = ExponentialBackoffRetryPolicy.builder()
                .initialDelay(Duration.ZERO)
                .maxDelay(Duration.ofSeconds(1))
                .build();

        try (JobExecutionEngine engine = new JobExecutionEngine(
                new DependencyManager(),
                new FcfsSchedulingPolicy(),
                2,
                registry,
                clock,
                Duration.ofMillis(10),
                zeroDelayRetry,
                DefaultFailureClassifier.defaults(),
                timeoutScheduler
        )) {
            engine.start();

            Job job = Job.builder("uncoop", "UNCOOPERATIVE")
                    .submittedAt(T0)
                    .timeout(Duration.ofSeconds(1))
                    .maxRetries(1)
                    .build();

            CompletableFuture<JobExecutionResult> future = engine.submit(job);
            assertThat(attempt1Running.await(3, TimeUnit.SECONDS)).isTrue();
            awaitCondition(() -> timeoutScheduler.scheduledCount() == 1);

            // Trigger timeout while Attempt #1 is still blocked ignoring interrupts
            timeoutScheduler.latestTask().fireIfActive();
            Thread.sleep(40);

            // Attempt #2 MUST NOT run concurrently while Attempt #1 is still active on worker-1
            assertThat(totalRuns.get()).isEqualTo(1);
            assertThat(maxConcurrentAttempts.get()).isEqualTo(1);
            assertThat(engine.activeWorkerCount()).isEqualTo(1);

            // Release Attempt #1 -> now Attempt #2 can safely start and complete
            releaseUncooperativeAttempt1.countDown();
            JobExecutionResult result = future.get(3, TimeUnit.SECONDS);

            assertThat(result.finalAttemptStatus()).isEqualTo(JobStatus.COMPLETED);
            assertThat(totalRuns.get()).isEqualTo(2);
            assertThat(maxConcurrentAttempts.get()).isEqualTo(1);
            assertThat(engine.availableWorkerCount()).isEqualTo(2);
            assertThat(engine.activeWorkerCount()).isZero();
        }
    }

    @Test
    void cancellingJobDuringRetryWaitingShouldPreventFutureRetryAndCascade() throws Exception {
        MutableClock clock = new MutableClock(T0);
        ControllableTimeoutScheduler timeoutScheduler = new ControllableTimeoutScheduler();
        JobHandlerRegistry registry = new JobHandlerRegistry();
        AtomicInteger runs = new AtomicInteger();

        registry.register("FAIL_ONCE", ctx -> {
            runs.incrementAndGet();
            throw new RuntimeException("Transient");
        });
        registry.register("CHILD", ctx -> {
        });

        RetryPolicy retryPolicy = ExponentialBackoffRetryPolicy.builder()
                .initialDelay(Duration.ofSeconds(30))
                .maxDelay(Duration.ofSeconds(60))
                .build();

        try (JobExecutionEngine engine = new JobExecutionEngine(
                new DependencyManager(),
                new FcfsSchedulingPolicy(),
                1,
                registry,
                clock,
                Duration.ofMillis(10),
                retryPolicy,
                DefaultFailureClassifier.defaults(),
                timeoutScheduler
        )) {
            engine.start();

            Job parent = Job.builder("parent", "FAIL_ONCE").submittedAt(T0).maxRetries(3).build();
            Job child = Job.builder("child", "CHILD").submittedAt(T0).addDependency(parent.getId()).build();
            List<CompletableFuture<JobExecutionResult>> futures = engine.submitBatch(List.of(parent, child));

            awaitCondition(() -> runs.get() == 1 && parent.getStatus() == JobStatus.WAITING);
            assertThat(engine.cancel(parent.getId(), "Operator cancelled during backoff")).isTrue();

            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).get(3, TimeUnit.SECONDS);
            assertThat(parent.getStatus()).isEqualTo(JobStatus.CANCELLED);
            assertThat(child.getStatus()).isEqualTo(JobStatus.CANCELLED);

            // Advance clock well past scheduled retry time -> must NOT re-run
            clock.advanceBy(Duration.ofSeconds(60));
            engine.triggerScheduleCheck();
            Thread.sleep(30);

            assertThat(runs.get()).isEqualTo(1);
            assertThat(engine.executionHistory(parent.getId())).hasSize(1);
            assertThat(engine.availableWorkerCount()).isEqualTo(1);
        }
    }

    @Test
    void staleAttemptSequenceCannotOverwriteNewerAttemptState() {
        Job job = Job.builder("fenced", "TASK").submittedAt(T0).maxRetries(2).build();
        job.promoteToReady(T0, true, "Ready");

        // Attempt 1 starts
        assertThat(job.tryStart(T0.plusSeconds(1))).isTrue();
        long attempt1Seq = job.getExecutionSequence();

        JobExecutionAttempt retryAttempt = new JobExecutionAttempt(
                1, false, "worker-1", T0.plusSeconds(1), T0.plusSeconds(2),
                JobStatus.WAITING, false, "err", RetryDecision.SCHEDULED_RETRY, T0.plusSeconds(5));
        assertThat(job.scheduleAutomaticRetryIfAttempt(
                attempt1Seq, T0.plusSeconds(5), T0.plusSeconds(2), "err", retryAttempt)).isTrue();

        // Attempt 2 starts
        assertThat(job.promoteToReady(T0.plusSeconds(5), true, "Retry due")).isTrue();
        assertThat(job.tryStart(T0.plusSeconds(5))).isTrue();
        long attempt2Seq = job.getExecutionSequence();
        assertThat(attempt2Seq).isGreaterThan(attempt1Seq);

        // Stale Attempt 1 callbacks must ALL be rejected
        JobExecutionAttempt staleComplete = new JobExecutionAttempt(
                1, false, "worker-1", T0.plusSeconds(1), T0.plusSeconds(6),
                JobStatus.COMPLETED, false, null, RetryDecision.NOT_APPLICABLE, null);
        JobExecutionAttempt staleFail = new JobExecutionAttempt(
                1, false, "worker-1", T0.plusSeconds(1), T0.plusSeconds(6),
                JobStatus.FAILED, true, "late timeout", RetryDecision.EXHAUSTED_RETRIES, null);

        assertThat(job.completeIfAttempt(attempt1Seq, T0.plusSeconds(6), staleComplete)).isFalse();
        assertThat(job.failIfAttempt(attempt1Seq, T0.plusSeconds(6), "late", staleFail)).isFalse();
        assertThat(job.scheduleAutomaticRetryIfAttempt(
                attempt1Seq, T0.plusSeconds(20), T0.plusSeconds(6), "late", retryAttempt)).isFalse();
        assertThat(job.recordCancelledAttemptIfMatches(attempt1Seq, T0.plusSeconds(6), "late", staleFail)).isFalse();

        // Attempt 2 remains RUNNING and finishes cleanly
        assertThat(job.getStatus()).isEqualTo(JobStatus.RUNNING);
        JobExecutionAttempt attempt2Complete = new JobExecutionAttempt(
                2, true, "worker-2", T0.plusSeconds(5), T0.plusSeconds(7),
                JobStatus.COMPLETED, false, null, RetryDecision.NOT_APPLICABLE, null);
        assertThat(job.completeIfAttempt(attempt2Seq, T0.plusSeconds(7), attempt2Complete)).isTrue();
        assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
        assertThat(job.getExecutionAttempts()).containsExactly(retryAttempt, attempt2Complete);
    }
}
