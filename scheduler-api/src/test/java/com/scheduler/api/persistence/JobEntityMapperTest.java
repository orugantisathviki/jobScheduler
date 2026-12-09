package com.scheduler.api.persistence;

import com.scheduler.api.persistence.entity.JobDependencyEntity;
import com.scheduler.api.persistence.entity.JobEntity;
import com.scheduler.api.persistence.entity.JobExecutionAttemptEntity;
import com.scheduler.api.persistence.entity.JobTransitionEntity;
import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobExecutionAttempt;
import com.scheduler.core.model.JobId;
import com.scheduler.core.model.JobStatus;
import com.scheduler.core.model.JobTransition;
import com.scheduler.core.model.RetryDecision;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class JobEntityMapperTest {

    private static final Instant T0 = Instant.parse("2026-01-01T10:00:00Z");

    private final JobEntityMapper mapper = new JobEntityMapper();

    @Test
    void shouldMapDomainJobAndInterruptedAttemptsRoundTripLosslessly() {
        JobId depId = JobId.generate();
        Job job = Job.builder("etl-load", "ETL")
                .payload("{\"batch\":42}")
                .priority(8)
                .estimatedDuration(Duration.ofSeconds(15))
                .submittedAt(T0)
                .scheduledAt(T0.plusSeconds(5))
                .deadline(T0.plusSeconds(120))
                .addDependency(depId)
                .maxRetries(2)
                .timeout(Duration.ofSeconds(45))
                .build();
        job.submitToWait(T0.plusSeconds(1), "Waiting on deps");
        job.promoteToReady(T0.plusSeconds(5), true, "Ready");
        job.start(T0.plusSeconds(6));

        JobExecutionAttempt interruptedAttempt = new JobExecutionAttempt(
                1,
                false,
                "worker-1",
                T0.plusSeconds(6),
                T0.plusSeconds(20),
                JobStatus.WAITING,
                false,
                true,
                StartupRecoveryService.CRASH_INTERRUPTION_REASON,
                RetryDecision.SCHEDULED_RETRY,
                T0.plusSeconds(30)
        );
        job.scheduleAutomaticRetryIfAttempt(
                1L, T0.plusSeconds(30), T0.plusSeconds(20),
                StartupRecoveryService.CRASH_INTERRUPTION_REASON, interruptedAttempt);

        JobEntity entity = mapper.toNewEntity(job);
        List<JobDependencyEntity> depEntities = mapper.toDependencyEntities(job);
        List<JobTransitionEntity> transitionEntities = job.getTransitions().stream()
                .map(t -> mapper.toTransitionEntity(job.getId().value(), t))
                .toList();
        JobExecutionAttemptEntity attemptEntity = mapper.toAttemptEntity(job.getId().value(), interruptedAttempt);

        assertThat(attemptEntity.getOutcomeStatus()).isEqualTo("INTERRUPTED");
        assertThat(entity.getExecutionSequence()).isEqualTo(1L);
        assertThat(entity.getRetryCount()).isEqualTo(1);

        Job restored = mapper.toDomainJob(entity, depEntities, transitionEntities, List.of(attemptEntity));
        Job.JobSnapshot snap = restored.snapshot();

        assertThat(snap.id()).isEqualTo(job.getId());
        assertThat(snap.status()).isEqualTo(JobStatus.WAITING);
        assertThat(snap.priority()).isEqualTo(8);
        assertThat(snap.retryCount()).isEqualTo(1);
        assertThat(snap.executionSequence()).isEqualTo(1L);
        assertThat(restored.getDependencyIds()).containsExactly(depId);
        assertThat(snap.transitions()).hasSize(4);
        assertThat(snap.executionAttempts()).singleElement().satisfies(a -> {
            assertThat(a.interrupted()).isTrue();
            assertThat(a.outcomeStatus()).isEqualTo(JobStatus.WAITING);
            assertThat(a.retryDecision()).isEqualTo(RetryDecision.SCHEDULED_RETRY);
            assertThat(a.nextRetryAt()).isEqualTo(T0.plusSeconds(30));
        });
    }
}
