package com.scheduler.api.persistence;

import com.scheduler.api.exception.JobConflictException;
import com.scheduler.api.persistence.entity.JobEntity;
import com.scheduler.api.persistence.entity.JobExecutionAttemptEntity;
import com.scheduler.api.persistence.jpa.JobDependencyJpaRepository;
import com.scheduler.api.persistence.jpa.JobExecutionAttemptJpaRepository;
import com.scheduler.api.persistence.jpa.JobJpaRepository;
import com.scheduler.api.persistence.jpa.JobTransitionJpaRepository;
import com.scheduler.core.exception.InvalidDependencyException;
import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobExecutionAttempt;
import com.scheduler.core.model.JobId;
import com.scheduler.core.model.JobStatus;
import com.scheduler.core.model.RetryDecision;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.ObjectOptimisticLockingFailureException;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "scheduler.worker-count=1",
        "scheduler.default-policy=PRIORITY"
})
class PostgresPersistenceIntegrationTest extends PostgresTestSupport {

    private static final Instant T0 = Instant.parse("2026-01-01T10:00:00Z");

    @Autowired
    private PostgresJobRepository jobRepository;

    @Autowired
    private JpaJobPersistenceAdapter persistenceAdapter;

    @Autowired
    private JobJpaRepository jobJpaRepository;

    @Autowired
    private JobDependencyJpaRepository dependencyJpaRepository;

    @Autowired
    private JobExecutionAttemptJpaRepository attemptJpaRepository;

    @Autowired
    private JobTransitionJpaRepository transitionJpaRepository;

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

    @Test
    void flywaySchemaConstraintsAndRoundTripPersistenceShouldWork() {
        Job root = Job.builder("root-job", "NOOP")
                .submittedAt(T0)
                .priority(9)
                .estimatedDuration(Duration.ofSeconds(3))
                .maxRetries(2)
                .timeout(Duration.ofSeconds(30))
                .build();
        root.promoteToReady(T0, true, "Ready");
        jobRepository.save(root);

        Job child = Job.builder("child-job", "NOOP")
                .submittedAt(T0.plusSeconds(1))
                .priority(5)
                .addDependency(root.getId())
                .build();
        child.submitToWait(T0.plusSeconds(1), "Waiting on root");
        jobRepository.save(child);

        Job reloadedChild = jobRepository.findById(child.getId()).orElseThrow();
        assertThat(reloadedChild.getName()).isEqualTo("child-job");
        assertThat(reloadedChild.getStatus()).isEqualTo(JobStatus.WAITING);
        assertThat(reloadedChild.getDependencyIds()).containsExactly(root.getId());
        assertThat(reloadedChild.getTransitions()).hasSize(1);

        // Pagination check
        assertThat(jobRepository.findAll(null, null, 0, 1)).hasSize(1);
        assertThat(jobRepository.findAll(null, null, 1, 1)).hasSize(1);

        // Soft-delete restriction while active dependent exists
        assertThatThrownBy(() -> jobRepository.deleteById(root.getId(), T0.plusSeconds(5)))
                .isInstanceOf(InvalidDependencyException.class);

        // Check DB constraint enforcement (priority out of bounds 1..10)
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO jobs (id, name, job_type, payload, status, priority, estimated_duration_ms, submitted_at, scheduled_at, retry_count, max_retries, timeout_ms, execution_sequence, version) "
                        + "VALUES (?, 'bad', 'NOOP', '', 'CREATED', 99, 0, NOW(), NOW(), 0, 0, 1000, 0, 0)",
                UUID.randomUUID()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void concurrentWorkersClaimingOneReadyJobShouldYieldExactlyOneDbClaim() throws Exception {
        Job job = Job.builder("contended", "NOOP").submittedAt(T0).build();
        job.promoteToReady(T0, true, "Ready");
        jobRepository.save(job);

        CountDownLatch startGate = new CountDownLatch(1);
        AtomicInteger successfulClaims = new AtomicInteger();

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> f1 = pool.submit(() -> {
                startGate.await();
                if (persistenceAdapter.tryClaimExecution(job, "worker-1", 1, T0.plusSeconds(1))) {
                    successfulClaims.incrementAndGet();
                }
                return null;
            });
            Future<?> f2 = pool.submit(() -> {
                startGate.await();
                if (persistenceAdapter.tryClaimExecution(job, "worker-2", 1, T0.plusSeconds(1))) {
                    successfulClaims.incrementAndGet();
                }
                return null;
            });
            startGate.countDown();
            f1.get();
            f2.get();
        }

        assertThat(successfulClaims.get()).isEqualTo(1);
        JobEntity persisted = jobJpaRepository.findByIdAndDeletedAtIsNull(job.getId().value()).orElseThrow();
        assertThat(persisted.getStatus()).isEqualTo(JobStatus.RUNNING);
        assertThat(persisted.getExecutionSequence()).isEqualTo(1L);
        assertThat(persisted.getVersion()).isEqualTo(1L);
        assertThat(attemptJpaRepository.findByJobIdOrderByAttemptNumberAsc(job.getId().value())).hasSize(1);
    }

    @Test
    void failedAttemptInsertionShouldRollBackClaimTransactionAtomically() {
        Job job = Job.builder("rollback-claim", "NOOP").submittedAt(T0).build();
        job.promoteToReady(T0, true, "Ready");
        jobRepository.save(job);

        // Pre-insert conflicting attempt_number=1 so tryClaimExecution hits UNIQUE(job_id, attempt_number)
        JobExecutionAttemptEntity conflicting = new JobExecutionAttemptEntity();
        conflicting.setId(UUID.randomUUID());
        conflicting.setJobId(job.getId().value());
        conflicting.setAttemptNumber(1);
        conflicting.setRetry(false);
        conflicting.setWorkerId("pre-existing");
        conflicting.setStartedAt(T0);
        conflicting.setOutcomeStatus("FAILED");
        conflicting.setTimedOut(false);
        conflicting.setRetryDecision(RetryDecision.EXHAUSTED_RETRIES);
        attemptJpaRepository.saveAndFlush(conflicting);

        assertThatThrownBy(() -> persistenceAdapter.tryClaimExecution(job, "worker-1", 1, T0.plusSeconds(1)))
                .isInstanceOf(DataIntegrityViolationException.class);

        // Job row update must have rolled back to READY with sequence=0 and null worker_id
        JobEntity persisted = jobJpaRepository.findByIdAndDeletedAtIsNull(job.getId().value()).orElseThrow();
        assertThat(persisted.getStatus()).isEqualTo(JobStatus.READY);
        assertThat(persisted.getExecutionSequence()).isZero();
        assertThat(persisted.getWorkerId()).isNull();
    }

    @Test
    void outcomePersistenceShouldBeAtomicAndRejectStaleExecutionSequence() {
        Job parent = Job.builder("parent", "NOOP").submittedAt(T0).maxRetries(1).build();
        parent.promoteToReady(T0, true, "Ready");
        jobRepository.save(parent);

        Job dependent = Job.builder("dependent", "NOOP").submittedAt(T0).addDependency(parent.getId()).build();
        dependent.submitToWait(T0, "Waiting");
        jobRepository.save(dependent);

        // Claim and complete Attempt 1
        assertThat(persistenceAdapter.tryClaimExecution(parent, "worker-1", 1, T0.plusSeconds(1))).isTrue();
        assertThat(parent.tryStart(T0.plusSeconds(1))).isTrue();
        JobExecutionAttempt attempt1 = new JobExecutionAttempt(
                1, false, "worker-1", T0.plusSeconds(1), T0.plusSeconds(3),
                JobStatus.COMPLETED, false, false, null, RetryDecision.NOT_APPLICABLE, null);
        assertThat(parent.completeIfAttempt(1L, T0.plusSeconds(3), attempt1)).isTrue();
        dependent.promoteToReady(T0.plusSeconds(3), true, "Prerequisite completed");

        persistenceAdapter.recordExecutionOutcome(parent, attempt1, List.of(dependent));

        JobEntity reloadedParent = jobJpaRepository.findByIdAndDeletedAtIsNull(parent.getId().value()).orElseThrow();
        JobEntity reloadedDep = jobJpaRepository.findByIdAndDeletedAtIsNull(dependent.getId().value()).orElseThrow();
        assertThat(reloadedParent.getStatus()).isEqualTo(JobStatus.COMPLETED);
        assertThat(reloadedDep.getStatus()).isEqualTo(JobStatus.READY);
        assertThat(attemptJpaRepository.findByJobIdOrderByAttemptNumberAsc(parent.getId().value()))
                .singleElement()
                .satisfies(a -> {
                    assertThat(a.getOutcomeStatus()).isEqualTo("COMPLETED");
                    assertThat(a.getFinishedAt()).isEqualTo(T0.plusSeconds(3));
                });

        // Stale sequence fencing: sequence=0 cannot overwrite sequence=1
        int fencedRows = jobJpaRepository.updateOutcomeFenced(
                parent.getId().value(), 0L, "FAILED", T0, T0.plusSeconds(10), 0, "stale error");
        assertThat(fencedRows).isZero();
        assertThat(jobJpaRepository.findByIdAndDeletedAtIsNull(parent.getId().value()).orElseThrow().getStatus())
                .isEqualTo(JobStatus.COMPLETED);

        // Soft delete parent (dependent is READY so still active -> must fail until dependent completes/cancels)
        dependent.cancel(T0.plusSeconds(4), "Done");
        jobRepository.saveAfterTransition(dependent);
        jobRepository.deleteById(parent.getId(), T0.plusSeconds(5));

        assertThat(jobRepository.findById(parent.getId())).isEmpty();
        // Audit history remains preserved in PostgreSQL after soft deletion
        assertThat(attemptJpaRepository.findByJobIdOrderByAttemptNumberAsc(parent.getId().value())).hasSize(1);
        assertThat(transitionJpaRepository.findByJobIdOrderByOccurredAtAscIdAsc(parent.getId().value())).isNotEmpty();
    }

    @Test
    void optimisticLockingShouldDetectConcurrentEntityUpdates() {
        Job job = Job.builder("optimistic", "NOOP").submittedAt(T0).build();
        job.promoteToReady(T0, true, "Ready");
        jobRepository.save(job);

        JobEntity copy1 = jobJpaRepository.findByIdAndDeletedAtIsNull(job.getId().value()).orElseThrow();
        JobEntity copy2 = jobJpaRepository.findByIdAndDeletedAtIsNull(job.getId().value()).orElseThrow();

        copy1.setPriority(9);
        jobJpaRepository.saveAndFlush(copy1);

        copy2.setPriority(2);
        assertThatThrownBy(() -> jobJpaRepository.saveAndFlush(copy2))
                .isInstanceOf(ObjectOptimisticLockingFailureException.class);
    }

    @Test
    void abortClaimedExecutionShouldReconcileDbClaimWhenInMemoryStartFails() {
        Job job = Job.builder("aborted-claim", "NOOP").submittedAt(T0).build();
        job.promoteToReady(T0, true, "Ready");
        jobRepository.save(job);

        assertThat(persistenceAdapter.tryClaimExecution(job, "worker-1", 1, T0.plusSeconds(1))).isTrue();
        job.tryCancel(T0.plusSeconds(2), "Cancelled right after DB claim");

        persistenceAdapter.abortClaimedExecution(
                job, 1, T0.plusSeconds(1), T0.plusSeconds(2), "In-memory start rejected");

        JobEntity reloaded = jobJpaRepository.findByIdAndDeletedAtIsNull(job.getId().value()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(JobStatus.CANCELLED);
        assertThat(reloaded.getExecutionOwner()).isNull();
        assertThat(reloaded.getWorkerId()).isNull();
        assertThat(reloaded.getLeaseUntil()).isNull();
        assertThat(attemptJpaRepository.findByJobIdOrderByAttemptNumberAsc(job.getId().value()))
                .singleElement()
                .satisfies(a -> assertThat(a.getOutcomeStatus()).isEqualTo("CANCELLED"));
    }
}
