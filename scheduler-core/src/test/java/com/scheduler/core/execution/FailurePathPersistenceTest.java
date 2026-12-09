package com.scheduler.core.execution;

import com.scheduler.core.dependency.DependencyManager;
import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobExecutionAttempt;
import com.scheduler.core.model.JobStatus;
import com.scheduler.core.policy.FcfsSchedulingPolicy;
import com.scheduler.core.retry.DefaultFailureClassifier;
import com.scheduler.core.retry.RetryPolicy;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FailurePathPersistenceTest {

    @Test
    void readyJobMustNotExecuteWhenClaimThrowsAndWorkerSlotMustRecover() throws Exception {
        JobHandlerRegistry registry = new JobHandlerRegistry();
        AtomicInteger handlerCalls = new AtomicInteger();
        registry.register("WORK", ctx -> handlerCalls.incrementAndGet());

        AtomicInteger claimAttempts = new AtomicInteger();
        JobPersistencePort throwingClaimPort = new JobPersistencePort() {
            @Override
            public boolean tryClaimExecution(Job job, String workerId, int attemptNumber, Instant startedAt) {
                claimAttempts.incrementAndGet();
                throw new IllegalStateException("Simulated DB connection loss");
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
                     Clock.systemUTC(),
                     Duration.ofMillis(20),
                     RetryPolicy.noRetries(),
                     DefaultFailureClassifier.defaults(),
                     timeoutScheduler,
                     throwingClaimPort
             )) {
            engine.start();
            Job job = Job.builder("db-fail", "WORK").submittedAt(Instant.now()).build();
            CompletableFuture<JobExecutionResult> future = engine.submit(job);

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while ((claimAttempts.get() == 0 || engine.availableWorkerCount() != 1) && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }

            assertThat(claimAttempts.get()).isGreaterThanOrEqualTo(1);
            assertThat(handlerCalls.get()).isZero();
            assertThat(job.getStatus()).isEqualTo(JobStatus.READY);
            assertThat(future.isDone()).isFalse();
            assertThat(engine.availableWorkerCount()).isEqualTo(1);
        }
    }

    @Test
    void claimedInDbThenCancelledBeforeTryStartMustAbortClaimWithoutRunningHandler() throws Exception {
        JobHandlerRegistry registry = new JobHandlerRegistry();
        AtomicInteger handlerCalls = new AtomicInteger();
        registry.register("WORK", ctx -> handlerCalls.incrementAndGet());

        AtomicBoolean abortCalled = new AtomicBoolean(false);
        AtomicReference<String> abortedReason = new AtomicReference<>();

        JobPersistencePort racePort = new JobPersistencePort() {
            @Override
            public boolean tryClaimExecution(Job job, String workerId, int attemptNumber, Instant startedAt) {
                // Simulate concurrent cancellation racing right after DB claim committed
                job.tryCancel(startedAt, "Concurrent cancel before tryStart");
                return true;
            }

            @Override
            public void abortClaimedExecution(
                    Job job,
                    int attemptNumber,
                    Instant startedAt,
                    Instant abortedAt,
                    String reason
            ) {
                abortCalled.set(true);
                abortedReason.set(reason);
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

        try (WorkerPool pool = new WorkerPool(
                1,
                Clock.systemUTC(),
                RetryPolicy.noRetries(),
                DefaultFailureClassifier.defaults(),
                new ScheduledExecutorTimeoutScheduler(),
                racePort
        )) {
            Instant now = Instant.now();
            Job job = Job.builder("race-abort", "WORK").submittedAt(now).build();
            job.promoteToReady(now, true, "Ready");

            WorkerPool.WorkerSlot slot = pool.tryAcquireSlot().orElseThrow();
            assertThat(pool.tryDispatch(job, slot, ctx -> handlerCalls.incrementAndGet(), r -> {})).isEmpty();

            assertThat(abortCalled.get()).isTrue();
            assertThat(abortedReason.get()).contains("CANCELLED");
            assertThat(handlerCalls.get()).isZero();
            assertThat(pool.availableWorkerCount()).isEqualTo(1);
            assertThat(pool.activeWorkerCount()).isZero();
        }
    }

    @Test
    void submitPersistenceFailureMustRollBackDependencyManagerState() {
        JobHandlerRegistry registry = new JobHandlerRegistry();
        try (JobExecutionEngine engine = new JobExecutionEngine(new FcfsSchedulingPolicy(), 1, registry)) {
            Job job = Job.builder("rollback-submit", "NOOP").submittedAt(Instant.now()).build();

            assertThatThrownBy(() -> engine.submit(job, j -> {
                throw new IllegalStateException("DB insert failed");
            })).isInstanceOf(IllegalStateException.class);

            assertThat(engine.findJob(job.getId())).isEmpty();
            assertThat(engine.queuedJobsSnapshot()).isEmpty();
            assertThat(engine.completionFuture(job.getId())).isEmpty();
        }
    }

    @Test
    void outcomePersistenceFailureMustNotLeakSlotAndMustNotEnqueueDependentsAheadOfDb() throws Exception {
        JobHandlerRegistry registry = new JobHandlerRegistry();
        registry.register("WORK", ctx -> {
        });

        AtomicBoolean outcomeCalled = new AtomicBoolean(false);
        JobPersistencePort failingOutcomePort = new JobPersistencePort() {
            @Override
            public boolean tryClaimExecution(Job job, String workerId, int attemptNumber, Instant startedAt) {
                return true;
            }

            @Override
            public void recordExecutionOutcome(Job job, JobExecutionAttempt attempt, List<Job> dependencyAffectedJobs) {
                outcomeCalled.set(true);
                throw new IllegalStateException("Simulated DB commit failure on outcome");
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
                     Clock.systemUTC(),
                     Duration.ofMillis(20),
                     RetryPolicy.noRetries(),
                     DefaultFailureClassifier.defaults(),
                     timeoutScheduler,
                     failingOutcomePort
             )) {
            engine.start();
            Instant now = Instant.now();
            Job parent = Job.builder("parent", "WORK").submittedAt(now).build();
            Job child = Job.builder("child", "WORK").submittedAt(now).addDependency(parent.getId()).build();
            engine.submitBatch(List.of(parent, child));

            CompletableFuture<JobExecutionResult> parentFuture = engine.completionFuture(parent.getId()).orElseThrow();
            assertThatThrownBy(() -> parentFuture.get(3, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IllegalStateException.class);

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (engine.availableWorkerCount() != 1 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }

            assertThat(outcomeCalled.get()).isTrue();
            // Worker slot must not leak even though onFinished callback threw
            assertThat(engine.availableWorkerCount()).isEqualTo(1);
            // Child must NOT be dispatched ahead of failed DB outcome commit
            Thread.sleep(40);
            assertThat(engine.queuedJobsSnapshot()).isEmpty();
        }
    }

    @Test
    void dbCompletionSucceedsWhileInMemoryDependentEnqueueRacesMustNotFailParentOrLeakSlot() throws Exception {
        JobHandlerRegistry registry = new JobHandlerRegistry();
        registry.register("WORK", ctx -> {
        });

        AtomicBoolean outcomePersisted = new AtomicBoolean(false);
        AtomicReference<Job> siblingToCorrupt = new AtomicReference<>();

        JobPersistencePort racingReleasePort = new JobPersistencePort() {
            @Override
            public boolean tryClaimExecution(Job job, String workerId, int attemptNumber, Instant startedAt) {
                return true;
            }

            @Override
            public void recordExecutionOutcome(Job job, JobExecutionAttempt attempt, List<Job> dependencyAffectedJobs) {
                outcomePersisted.set(true);
                // DB commit for parent completion succeeded; simulate concurrent cancellation of one promoted dependent
                // right before engine.readyQueue.enqueue(...) runs.
                Job victim = siblingToCorrupt.get();
                if (victim != null && !victim.getId().equals(job.getId())) {
                    victim.tryCancel(Instant.now(), "Concurrent cancel racing with in-memory release");
                }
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
                     Clock.systemUTC(),
                     Duration.ofMillis(20),
                     RetryPolicy.noRetries(),
                     DefaultFailureClassifier.defaults(),
                     timeoutScheduler,
                     racingReleasePort
             )) {
            engine.start();
            Instant now = Instant.now();
            Job parent = Job.builder("parent", "WORK").submittedAt(now).build();
            Job cancelledChild = Job.builder("child-1", "WORK").submittedAt(now).addDependency(parent.getId()).build();
            Job healthyChild = Job.builder("child-2", "WORK").submittedAt(now).addDependency(parent.getId()).build();
            siblingToCorrupt.set(cancelledChild);

            engine.submitBatch(List.of(parent, cancelledChild, healthyChild));

            JobExecutionResult parentResult = engine.completionFuture(parent.getId())
                    .orElseThrow()
                    .get(3, TimeUnit.SECONDS);
            JobExecutionResult healthyChildResult = engine.completionFuture(healthyChild.getId())
                    .orElseThrow()
                    .get(3, TimeUnit.SECONDS);

            assertThat(outcomePersisted.get()).isTrue();
            assertThat(parentResult.finalAttemptStatus()).isEqualTo(JobStatus.COMPLETED);
            assertThat(healthyChildResult.finalAttemptStatus()).isEqualTo(JobStatus.COMPLETED);
            assertThat(cancelledChild.getStatus()).isEqualTo(JobStatus.CANCELLED);
            assertThat(engine.availableWorkerCount()).isEqualTo(1);
        }
    }
}
