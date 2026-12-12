package com.scheduler.api.persistence;

import com.scheduler.api.persistence.entity.JobDependencyEntity;
import com.scheduler.api.persistence.entity.JobDependencyId;
import com.scheduler.api.persistence.entity.JobEntity;
import com.scheduler.api.persistence.entity.JobExecutionAttemptEntity;
import com.scheduler.api.persistence.entity.SchedulerConfigEntity;
import com.scheduler.api.persistence.jpa.JobDependencyJpaRepository;
import com.scheduler.api.persistence.jpa.JobExecutionAttemptJpaRepository;
import com.scheduler.api.persistence.jpa.JobJpaRepository;
import com.scheduler.api.persistence.jpa.JobTransitionJpaRepository;
import com.scheduler.api.persistence.jpa.SchedulerConfigJpaRepository;
import com.scheduler.core.execution.JobExecutionEngine;
import com.scheduler.core.execution.JobHandlerRegistry;
import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobId;
import com.scheduler.core.model.JobStatus;
import com.scheduler.core.model.RetryDecision;
import com.scheduler.core.policy.SchedulingPolicyType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "scheduler.worker-count=2",
        "scheduler.default-policy=FCFS",
        "scheduler.schedule-poll-interval-ms=20",
        "scheduler.retry.initial-delay-ms=10",
        "scheduler.retry.max-delay-ms=50",
        "scheduler.retry.jitter-factor=0.0"
})
class PostgresCrashRecoveryIntegrationTest extends PostgresTestSupport {

    @Autowired
    private StartupRecoveryService recoveryService;

    @Autowired
    private JobExecutionEngine engine;

    @Autowired
    private JobHandlerRegistry handlerRegistry;

    @Autowired
    private JobJpaRepository jobJpaRepository;

    @Autowired
    private JobDependencyJpaRepository dependencyJpaRepository;

    @Autowired
    private JobExecutionAttemptJpaRepository attemptJpaRepository;

    @Autowired
    private JobTransitionJpaRepository transitionJpaRepository;

    @Autowired
    private SchedulerConfigJpaRepository configJpaRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    @AfterEach
    void cleanDatabase() {
        jdbcTemplate.execute("DELETE FROM job_transitions");
        jdbcTemplate.execute("DELETE FROM job_execution_attempts");
        jdbcTemplate.execute("DELETE FROM job_dependencies");
        jdbcTemplate.execute("DELETE FROM jobs");
        jdbcTemplate.execute("DELETE FROM scheduler_config");
    }

    private JobEntity seedJob(UUID id, String name, String type, JobStatus status, int retryCount, int maxRetries, Instant scheduledAt) {
        Instant base = Instant.now().minusSeconds(60);
        JobEntity e = new JobEntity();
        e.setId(id);
        e.setName(name);
        e.setJobType(type);
        e.setPayload("");
        e.setStatus(status);
        e.setPriority(5);
        e.setEstimatedDurationMs(10);
        e.setSubmittedAt(base);
        e.setScheduledAt(scheduledAt);
        e.setStartedAt(status == JobStatus.RUNNING || status == JobStatus.COMPLETED ? base.plusSeconds(1) : null);
        e.setCompletedAt(status == JobStatus.COMPLETED || status == JobStatus.CANCELLED || status == JobStatus.FAILED
                ? base.plusSeconds(2) : null);
        e.setRetryCount(retryCount);
        e.setMaxRetries(maxRetries);
        e.setTimeoutMs(5000);
        e.setExecutionSequence(status == JobStatus.RUNNING || status == JobStatus.COMPLETED ? 1L : 0L);
        return jobJpaRepository.saveAndFlush(e);
    }

    private void seedRunningAttempt(UUID jobId, int attemptNumber) {
        JobExecutionAttemptEntity attempt = new JobExecutionAttemptEntity();
        attempt.setId(UUID.randomUUID());
        attempt.setJobId(jobId);
        attempt.setAttemptNumber(attemptNumber);
        attempt.setRetry(attemptNumber > 1);
        attempt.setWorkerId("crashed-worker-1");
        attempt.setStartedAt(Instant.now().minusSeconds(30));
        attempt.setOutcomeStatus("RUNNING");
        attempt.setTimedOut(false);
        attempt.setRetryDecision(RetryDecision.NOT_APPLICABLE);
        attemptJpaRepository.saveAndFlush(attempt);
    }

    @Test
    void shouldRecoverRunningCompletedWaitingAndCancelledJobsAcrossSimulatedRestart() throws Exception {
        AtomicInteger completedRuns = new AtomicInteger();
        AtomicInteger retryableRuns = new AtomicInteger();
        AtomicInteger nonRetryableRuns = new AtomicInteger();
        AtomicInteger dependentRuns = new AtomicInteger();

        handlerRegistry.register("COMPLETED_GUARD", ctx -> completedRuns.incrementAndGet());
        handlerRegistry.register("RECOVER_RETRY", ctx -> retryableRuns.incrementAndGet());
        handlerRegistry.register("RECOVER_FAIL", ctx -> nonRetryableRuns.incrementAndGet());
        handlerRegistry.register("DEP_WORK", ctx -> dependentRuns.incrementAndGet());

        // Persist custom scheduler_config
        SchedulerConfigEntity cfg = new SchedulerConfigEntity();
        cfg.setId(SchedulerConfigEntity.DEFAULT_ID);
        cfg.setSchedulingPolicy(SchedulingPolicyType.SJF);
        cfg.setPriorityWeight(10.0);
        cfg.setAgingRatePerSecond(1.0);
        cfg.setDeadlineUrgencyWeight(50.0);
        cfg.setDeadlineWindowMs(300_000L);
        cfg.setWorkerCount(2);
        cfg.setFailurePolicy(com.scheduler.core.dependency.DependencyFailurePolicy.FAIL_CASCADE);
        cfg.setUpdatedAt(Instant.now());
        configJpaRepository.saveAndFlush(cfg);

        Instant past = Instant.now().minusSeconds(10);
        UUID completedId = UUID.randomUUID();
        UUID runningZeroRetryId = UUID.randomUUID();
        UUID runningRetryableId = UUID.randomUUID();
        UUID waitingAfterRetryableId = UUID.randomUUID();
        UUID waitingPastScheduleId = UUID.randomUUID();
        UUID cancelledRootId = UUID.randomUUID();
        UUID uncancelledChildId = UUID.randomUUID();

        seedJob(completedId, "already-done", "COMPLETED_GUARD", JobStatus.COMPLETED, 0, 2, past);
        seedJob(runningZeroRetryId, "crash-no-retry", "RECOVER_FAIL", JobStatus.RUNNING, 0, 0, past);
        seedRunningAttempt(runningZeroRetryId, 1);

        seedJob(runningRetryableId, "crash-retryable", "RECOVER_RETRY", JobStatus.RUNNING, 0, 2, past);
        seedRunningAttempt(runningRetryableId, 1);

        seedJob(waitingAfterRetryableId, "downstream-dep", "DEP_WORK", JobStatus.WAITING, 0, 0, past);
        dependencyJpaRepository.saveAndFlush(new JobDependencyEntity(
                new JobDependencyId(waitingAfterRetryableId, runningRetryableId)));

        seedJob(waitingPastScheduleId, "due-after-restart", "DEP_WORK", JobStatus.WAITING, 0, 0, past);
        dependencyJpaRepository.saveAndFlush(new JobDependencyEntity(
                new JobDependencyId(waitingPastScheduleId, completedId)));

        seedJob(cancelledRootId, "cancelled-root", "COMPLETED_GUARD", JobStatus.CANCELLED, 0, 0, past);
        seedJob(uncancelledChildId, "stale-waiting-child", "COMPLETED_GUARD", JobStatus.WAITING, 0, 0, past);
        dependencyJpaRepository.saveAndFlush(new JobDependencyEntity(
                new JobDependencyId(uncancelledChildId, cancelledRootId)));

        StartupRecoveryService.RecoveryReport report = recoveryService.recover();
        assertThat(report.totalRestored()).isEqualTo(7);
        assertThat(report.recoveredRunning()).isEqualTo(2);
        assertThat(report.requeuedRunning()).isEqualTo(1);
        assertThat(report.failedRunning()).isEqualTo(1);
        assertThat(engine.activePolicyType()).isEqualTo(SchedulingPolicyType.SJF);

        // Wait for recovered jobs to finish executing
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            JobEntity dep = jobJpaRepository.findByIdAndDeletedAtIsNull(waitingAfterRetryableId).orElseThrow();
            JobEntity due = jobJpaRepository.findByIdAndDeletedAtIsNull(waitingPastScheduleId).orElseThrow();
            if (dep.getStatus() == JobStatus.COMPLETED && due.getStatus() == JobStatus.COMPLETED) {
                break;
            }
            Thread.sleep(20);
        }

        // COMPLETED never re-executed; max_retries=0 RUNNING moved to FAILED without re-execution
        assertThat(completedRuns.get()).isZero();
        assertThat(nonRetryableRuns.get()).isZero();
        assertThat(retryableRuns.get()).isEqualTo(1);
        assertThat(dependentRuns.get()).isEqualTo(2);

        // Verify INTERRUPTED attempt closed without duplicating attempt #1, and attempt #2 succeeded
        List<JobExecutionAttemptEntity> retryAttempts = attemptJpaRepository
                .findByJobIdOrderByAttemptNumberAsc(runningRetryableId);
        assertThat(retryAttempts).hasSize(2);
        assertThat(retryAttempts.get(0).getAttemptNumber()).isEqualTo(1);
        assertThat(retryAttempts.get(0).getOutcomeStatus()).isEqualTo("INTERRUPTED");
        assertThat(retryAttempts.get(0).getFailureReason()).isEqualTo(StartupRecoveryService.CRASH_INTERRUPTION_REASON);
        assertThat(retryAttempts.get(1).getAttemptNumber()).isEqualTo(2);
        assertThat(retryAttempts.get(1).getOutcomeStatus()).isEqualTo("COMPLETED");

        JobEntity failedCrashJob = jobJpaRepository.findByIdAndDeletedAtIsNull(runningZeroRetryId).orElseThrow();
        assertThat(failedCrashJob.getStatus()).isEqualTo(JobStatus.FAILED);
        assertThat(attemptJpaRepository.findByJobIdOrderByAttemptNumberAsc(runningZeroRetryId))
                .singleElement()
                .satisfies(a -> assertThat(a.getOutcomeStatus()).isEqualTo("INTERRUPTED"));

        JobEntity cascadedChild = jobJpaRepository.findByIdAndDeletedAtIsNull(uncancelledChildId).orElseThrow();
        assertThat(cascadedChild.getStatus()).isEqualTo(JobStatus.CANCELLED);
        assertThat(transitionJpaRepository.findByJobIdOrderByOccurredAtAscIdAsc(runningRetryableId))
                .isNotEmpty();
    }
}
