package com.scheduler.core.execution;

import com.scheduler.core.dependency.DependencyFailurePolicy;
import com.scheduler.core.dependency.DependencyManager;
import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobExecutionAttempt;
import com.scheduler.core.model.JobStatus;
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
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class SchedulerMetricsLifecycleTest {

    private static final Instant T0 = Instant.parse("2026-01-01T10:00:00Z");

    @Test
    void submissionCompletionAndDurationsAreReportedAccurately() throws Exception {
        MutableClock clock = new MutableClock(T0);
        ControllableTimeoutScheduler timeoutScheduler = new ControllableTimeoutScheduler();
        RecordingMetricsListener listener = new RecordingMetricsListener();

        CountDownLatch handlerEntered = new CountDownLatch(1);
        CountDownLatch handlerFinish = new CountDownLatch(1);
        JobHandlerRegistry registry = new JobHandlerRegistry();
        registry.register("TIMED", ctx -> {
            handlerEntered.countDown();
            handlerFinish.await(2, TimeUnit.SECONDS);
        });

        try (JobExecutionEngine engine = new JobExecutionEngine(
                new DependencyManager(DependencyFailurePolicy.FAIL_CASCADE),
                new FcfsSchedulingPolicy(),
                1,
                registry,
                clock,
                Duration.ofMillis(10),
                RetryPolicy.noRetries(),
                DefaultFailureClassifier.defaults(),
                timeoutScheduler,
                JobPersistencePort.NO_OP,
                listener
        )) {
            Job job = Job.builder("metric-job", "TIMED")
                    .submittedAt(T0)
                    .timeout(Duration.ofSeconds(10))
                    .build();

            CompletableFuture<JobExecutionResult> future = engine.submit(job);
            assertThat(listener.submitted.get()).isEqualTo(1);
            assertThat(engine.readyQueueSize()).isEqualTo(1);
            assertThat(engine.waitingQueueSize()).isZero();

            // Advance clock by 250ms before starting engine dispatch -> queue wait = 250ms
            clock.advanceBy(Duration.ofMillis(250));
            engine.start();

            assertThat(handlerEntered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(engine.activeWorkerCount()).isEqualTo(1);
            assertThat(engine.availableWorkerCount()).isZero();
            assertThat(listener.started.get()).isEqualTo(1);
            assertThat(listener.lastQueueWait.get()).isEqualTo(Duration.ofMillis(250));

            // Advance clock by 120ms while worker runs -> execution duration = 120ms
            clock.advanceBy(Duration.ofMillis(120));
            handlerFinish.countDown();

            JobExecutionResult result = future.get(2, TimeUnit.SECONDS);
            assertThat(result.finalAttemptStatus()).isEqualTo(JobStatus.COMPLETED);
            assertThat(listener.completed.get()).isEqualTo(1);
            assertThat(listener.finishedAttempts.get()).isEqualTo(1);
            assertThat(listener.lastExecDuration.get()).isEqualTo(Duration.ofMillis(120));
            assertThat(listener.failed.get()).isZero();
            assertThat(listener.retried.get()).isZero();
            assertThat(listener.timedOut.get()).isZero();
            assertThat(listener.cancelled.get()).isZero();
            assertThat(engine.activeWorkerCount()).isZero();
            assertThat(engine.availableWorkerCount()).isEqualTo(1);
        }
    }

    @Test
    void retryTimeoutAndFailureMetricsTrackEveryTransitionWithoutSlotLeaks() throws Exception {
        MutableClock clock = new MutableClock(T0);
        ControllableTimeoutScheduler timeoutScheduler = new ControllableTimeoutScheduler();
        RecordingMetricsListener listener = new RecordingMetricsListener();

        AtomicInteger runs = new AtomicInteger();
        CountDownLatch attempt1Entered = new CountDownLatch(1);
        JobHandlerRegistry registry = new JobHandlerRegistry();
        registry.register("FLAKY_TIMEOUT", ctx -> {
            int run = runs.incrementAndGet();
            if (run == 1) {
                attempt1Entered.countDown();
                try {
                    Thread.sleep(5_000);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
            throw new IllegalStateException("Persistent outage on attempt 2");
        });

        RetryPolicy retryPolicy = ExponentialBackoffRetryPolicy.builder()
                .initialDelay(Duration.ofMillis(20))
                .maxDelay(Duration.ofMillis(20))
                .multiplier(1.0)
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
                timeoutScheduler,
                JobPersistencePort.NO_OP,
                listener
        )) {
            engine.start();
            Job job = Job.builder("retry-timeout", "FLAKY_TIMEOUT")
                    .submittedAt(T0)
                    .maxRetries(1)
                    .timeout(Duration.ofMillis(500))
                    .build();

            CompletableFuture<JobExecutionResult> future = engine.submit(job);
            assertThat(attempt1Entered.await(2, TimeUnit.SECONDS)).isTrue();

            long timeoutRegDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (timeoutScheduler.scheduledCount() < 1 && System.nanoTime() < timeoutRegDeadline) {
                Thread.sleep(5);
            }
            assertThat(timeoutScheduler.scheduledCount()).isGreaterThanOrEqualTo(1);
            timeoutScheduler.latestTask().fireIfActive();

            long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (listener.retried.get() < 1 && System.nanoTime() < waitDeadline) {
                Thread.sleep(5);
            }
            assertThat(listener.timedOut.get()).isEqualTo(1);
            assertThat(listener.retried.get()).isEqualTo(1);
            assertThat(listener.failed.get()).isZero();

            // Advance past backoff so attempt #2 runs and exhausts retries
            clock.advanceBy(Duration.ofMillis(25));
            engine.triggerScheduleCheck();

            JobExecutionResult finalResult = future.get(2, TimeUnit.SECONDS);
            assertThat(finalResult.finalAttemptStatus()).isEqualTo(JobStatus.FAILED);
            assertThat(listener.failed.get()).isEqualTo(1);
            assertThat(listener.finishedAttempts.get()).isEqualTo(2);
            assertThat(listener.completed.get()).isZero();
            assertThat(engine.activeWorkerCount()).isZero();
            assertThat(engine.availableWorkerCount()).isEqualTo(1);
        }
    }

    @Test
    void failedDbClaimMustNeverIncrementExecutionOrCompletionMetrics() throws Exception {
        RecordingMetricsListener listener = new RecordingMetricsListener();
        JobHandlerRegistry registry = new JobHandlerRegistry();
        AtomicInteger handlerCalls = new AtomicInteger();
        registry.register("WORK", ctx -> handlerCalls.incrementAndGet());

        AtomicInteger claimRejections = new AtomicInteger();
        JobPersistencePort rejectingPort = new JobPersistencePort() {
            @Override
            public boolean tryClaimExecution(Job job, String workerId, int attemptNumber, Instant startedAt) {
                claimRejections.incrementAndGet();
                return false;
            }

            @Override
            public void recordExecutionOutcome(Job job, JobExecutionAttempt attempt, List<Job> dependencyAffectedJobs) {
            }

            @Override
            public void persistPromotedJobs(List<Job> promotedJobs) {
            }

            @Override
            public void persistCancellation(Job cancelledJob, List<Job> cascadeCancelled) {
            }
        };

        try (ScheduledExecutorTimeoutScheduler timeoutScheduler = new ScheduledExecutorTimeoutScheduler();
             JobExecutionEngine engine = new JobExecutionEngine(
                     new DependencyManager(),
                     new FcfsSchedulingPolicy(),
                     1,
                     registry,
                     new MutableClock(T0),
                     Duration.ofMillis(10),
                     RetryPolicy.noRetries(),
                     DefaultFailureClassifier.defaults(),
                     timeoutScheduler,
                     rejectingPort,
                     listener
             )) {
            engine.start();
            Job job = Job.builder("reject-claim", "WORK").submittedAt(T0).build();
            engine.submit(job);

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (claimRejections.get() < 1 && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertThat(claimRejections.get()).isGreaterThanOrEqualTo(1);
            assertThat(listener.submitted.get()).isEqualTo(1);
            assertThat(listener.started.get()).isZero();
            assertThat(listener.finishedAttempts.get()).isZero();
            assertThat(listener.completed.get()).isZero();
            assertThat(handlerCalls.get()).isZero();
            assertThat(engine.activeWorkerCount()).isZero();
            assertThat(engine.availableWorkerCount()).isEqualTo(1);
        }
    }

    @Test
    void cancellingRunningAndQueuedJobCountsCancellationOncePerJobAndReleasesWorkersOnExceptions() throws Exception {
        AtomicInteger cancelCount = new AtomicInteger();
        AtomicInteger failedCount = new AtomicInteger();
        SchedulerMetricsListener faultyListener = new SchedulerMetricsListener() {
            @Override
            public void onExecutionStarted(Job job, int attemptNumber, Duration queueWaitDuration) {
                throw new IllegalStateException("Injected listener failure on start");
            }

            @Override
            public void onJobCancelled(Job job) {
                cancelCount.incrementAndGet();
            }

            @Override
            public void onJobFailed(Job job) {
                failedCount.incrementAndGet();
            }
        };

        CountDownLatch runningEntered = new CountDownLatch(1);
        JobHandlerRegistry registry = new JobHandlerRegistry();
        registry.register("HOLD", ctx -> {
            runningEntered.countDown();
            while (!ctx.isCancellationRequested()) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            ctx.throwIfCancelled();
        });
        registry.register("CRASH", ctx -> {
            throw new IllegalStateException("Boom");
        });

        try (ScheduledExecutorTimeoutScheduler timeoutScheduler = new ScheduledExecutorTimeoutScheduler();
             JobExecutionEngine engine = new JobExecutionEngine(
                     new DependencyManager(),
                     new FcfsSchedulingPolicy(),
                     1,
                     registry,
                     new MutableClock(T0),
                     Duration.ofMillis(10),
                     RetryPolicy.noRetries(),
                     DefaultFailureClassifier.defaults(),
                     timeoutScheduler,
                     JobPersistencePort.NO_OP,
                     faultyListener
             )) {
            engine.start();
            Job running = Job.builder("running-cancel", "HOLD").submittedAt(T0).build();
            Job queued = Job.builder("queued-cancel", "HOLD").submittedAt(T0).build();
            CompletableFuture<JobExecutionResult> runningFuture = engine.submit(running);
            assertThat(runningEntered.await(2, TimeUnit.SECONDS)).isTrue();
            engine.submit(queued);
            assertThat(engine.readyQueueSize()).isEqualTo(1);

            assertThat(engine.cancel(queued.getId(), "Operator cancel queued")).isTrue();
            assertThat(engine.cancel(running.getId(), "Operator cancel running")).isTrue();
            runningFuture.get(2, TimeUnit.SECONDS);

            Job crashing = Job.builder("crasher", "CRASH").submittedAt(T0).build();
            engine.submit(crashing).get(2, TimeUnit.SECONDS);

            assertThat(cancelCount.get()).isEqualTo(2);
            assertThat(failedCount.get()).isEqualTo(1);
            assertThat(engine.activeWorkerCount()).isZero();
            assertThat(engine.availableWorkerCount()).isEqualTo(1);
        }
    }

    private static final class RecordingMetricsListener implements SchedulerMetricsListener {
        private final AtomicInteger submitted = new AtomicInteger();
        private final AtomicInteger started = new AtomicInteger();
        private final AtomicInteger finishedAttempts = new AtomicInteger();
        private final AtomicInteger completed = new AtomicInteger();
        private final AtomicInteger failed = new AtomicInteger();
        private final AtomicInteger cancelled = new AtomicInteger();
        private final AtomicInteger retried = new AtomicInteger();
        private final AtomicInteger timedOut = new AtomicInteger();
        private final AtomicReference<Duration> lastQueueWait = new AtomicReference<>();
        private final AtomicReference<Duration> lastExecDuration = new AtomicReference<>();

        @Override
        public void onJobSubmitted(Job job) {
            submitted.incrementAndGet();
        }

        @Override
        public void onExecutionStarted(Job job, int attemptNumber, Duration queueWaitDuration) {
            started.incrementAndGet();
            lastQueueWait.set(queueWaitDuration);
        }

        @Override
        public void onAttemptFinished(JobExecutionResult result, Duration executionDuration) {
            finishedAttempts.incrementAndGet();
            lastExecDuration.set(executionDuration);
        }

        @Override
        public void onJobCompleted(Job job, JobExecutionResult result) {
            completed.incrementAndGet();
        }

        @Override
        public void onJobFailed(Job job) {
            failed.incrementAndGet();
        }

        @Override
        public void onJobCancelled(Job job) {
            cancelled.incrementAndGet();
        }

        @Override
        public void onRetryScheduled(Job job, Instant nextRetryAt) {
            retried.incrementAndGet();
        }

        @Override
        public void onJobTimedOut(Job job, int attemptNumber) {
            timedOut.incrementAndGet();
        }
    }
}
