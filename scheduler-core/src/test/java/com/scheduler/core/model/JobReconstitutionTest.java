package com.scheduler.core.model;

import com.scheduler.core.dependency.DependencyManager;
import com.scheduler.core.exception.InvalidJobConfigurationException;
import com.scheduler.core.execution.JobExecutionEngine;
import com.scheduler.core.execution.JobExecutionResult;
import com.scheduler.core.execution.JobHandlerRegistry;
import com.scheduler.core.execution.JobPersistencePort;
import com.scheduler.core.execution.ScheduledExecutorTimeoutScheduler;
import com.scheduler.core.policy.FcfsSchedulingPolicy;
import com.scheduler.core.retry.DefaultFailureClassifier;
import com.scheduler.core.retry.RetryPolicy;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JobReconstitutionTest {

    private static final Instant T0 = Instant.parse("2026-01-01T10:00:00Z");

    @Test
    void reconstituteShouldRestoreExactStateAndHistoriesWithoutReplayingTransitions() {
        JobId depId = JobId.generate();
        JobId jobId = JobId.generate();
        JobTransition transition1 = new JobTransition(JobStatus.CREATED, JobStatus.WAITING, T0, "Deps");
        JobTransition transition2 = new JobTransition(JobStatus.WAITING, JobStatus.READY, T0.plusSeconds(5), "Ready");
        JobTransition transition3 = new JobTransition(JobStatus.READY, JobStatus.RUNNING, T0.plusSeconds(6), "Claimed");
        JobTransition transition4 = new JobTransition(JobStatus.RUNNING, JobStatus.COMPLETED, T0.plusSeconds(8), "Done");

        JobExecutionAttempt attempt1 = new JobExecutionAttempt(
                1, false, "worker-1", T0.plusSeconds(6), T0.plusSeconds(8),
                JobStatus.COMPLETED, false, false, null, RetryDecision.NOT_APPLICABLE, null);

        Job restored = Job.reconstitute(new Job.ReconstituteSpec(
                jobId,
                "restored-etl",
                "ETL",
                "{\"table\":\"orders\"}",
                JobStatus.COMPLETED,
                9,
                Duration.ofSeconds(2),
                T0,
                T0.plusSeconds(5),
                T0.plusSeconds(60),
                T0.plusSeconds(6),
                T0.plusSeconds(8),
                Set.of(depId),
                1,
                3,
                Duration.ofSeconds(30),
                1L,
                null,
                List.of(transition1, transition2, transition3, transition4),
                List.of(attempt1)
        ));

        Job.JobSnapshot snap = restored.snapshot();
        assertThat(snap.id()).isEqualTo(jobId);
        assertThat(snap.status()).isEqualTo(JobStatus.COMPLETED);
        assertThat(snap.priority()).isEqualTo(9);
        assertThat(snap.retryCount()).isEqualTo(1);
        assertThat(snap.maxRetries()).isEqualTo(3);
        assertThat(snap.executionSequence()).isEqualTo(1L);
        assertThat(snap.transitions()).containsExactly(transition1, transition2, transition3, transition4);
        assertThat(snap.executionAttempts()).containsExactly(attempt1);
        assertThat(restored.getDependencyIds()).containsExactly(depId);
        assertThat(restored.tryStart(T0.plusSeconds(10))).isFalse();
    }

    @Test
    void reconstituteShouldRejectInvalidStateOrConfiguration() {
        JobId jobId = JobId.generate();

        // Missing completedAt for COMPLETED job
        assertThatThrownBy(() -> Job.reconstitute(new Job.ReconstituteSpec(
                jobId, "bad", "TYPE", "", JobStatus.COMPLETED, 5, Duration.ZERO,
                T0, T0, null, T0, null, Set.of(), 0, 0, Duration.ofSeconds(5),
                1L, null, List.of(), List.of()
        ))).isInstanceOf(InvalidJobConfigurationException.class);

        // Self-dependency rejected
        assertThatThrownBy(() -> Job.reconstitute(new Job.ReconstituteSpec(
                jobId, "bad", "TYPE", "", JobStatus.WAITING, 5, Duration.ZERO,
                T0, T0, null, null, null, Set.of(jobId), 0, 0, Duration.ofSeconds(5),
                0L, null, List.of(), List.of()
        ))).isInstanceOf(InvalidJobConfigurationException.class);
    }

    @Test
    void engineShouldNeverExecuteHandlerIfDurableClaimReturnsFalse() throws Exception {
        JobHandlerRegistry registry = new JobHandlerRegistry();
        AtomicInteger handlerExecutions = new AtomicInteger();
        registry.register("WORK", ctx -> handlerExecutions.incrementAndGet());

        JobPersistencePort rejectingPort = new JobPersistencePort() {
            @Override
            public boolean tryClaimExecution(Job job, String workerId, int attemptNumber, Instant startedAt) {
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
                     Clock.systemUTC(),
                     Duration.ofMillis(20),
                     RetryPolicy.noRetries(),
                     DefaultFailureClassifier.defaults(),
                     timeoutScheduler,
                     rejectingPort
             )) {
            engine.start();
            Job job = Job.builder("unclaimed", "WORK").submittedAt(Instant.now()).build();
            CompletableFuture<JobExecutionResult> future = engine.submit(job);

            Thread.sleep(60);
            assertThat(handlerExecutions.get()).isZero();
            assertThat(job.getStatus()).isEqualTo(JobStatus.READY);
            assertThat(future.isDone()).isFalse();
            assertThat(engine.availableWorkerCount()).isEqualTo(1);
        }
    }
}
