package com.scheduler.api.persistence;

import com.scheduler.api.persistence.entity.JobDependencyEntity;
import com.scheduler.api.persistence.entity.JobDependencyId;
import com.scheduler.api.persistence.entity.JobEntity;
import com.scheduler.api.persistence.entity.JobExecutionAttemptEntity;
import com.scheduler.api.persistence.entity.JobTransitionEntity;
import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobExecutionAttempt;
import com.scheduler.core.model.JobId;
import com.scheduler.core.model.JobStatus;
import com.scheduler.core.model.JobTransition;
import com.scheduler.core.model.RetryDecision;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Bidirectional mapper between pure {@code scheduler-core} domain models and JPA entities.
 */
@Component
public class JobEntityMapper {

    public JobEntity toNewEntity(Job job) {
        JobEntity entity = new JobEntity();
        applySnapshot(job, entity);
        return entity;
    }

    public void applySnapshot(Job job, JobEntity entity) {
        Job.JobSnapshot snap = job.snapshot();
        entity.setId(snap.id().value());
        entity.setName(snap.name());
        entity.setJobType(snap.jobType());
        entity.setPayload(job.getPayload());
        entity.setStatus(snap.status());
        entity.setPriority(snap.priority());
        entity.setEstimatedDurationMs(snap.estimatedDuration().toMillis());
        entity.setSubmittedAt(snap.submittedAt());
        entity.setScheduledAt(snap.scheduledAt());
        entity.setDeadline(snap.deadline());
        entity.setStartedAt(snap.startedAt());
        entity.setCompletedAt(snap.completedAt());
        entity.setRetryCount(snap.retryCount());
        entity.setMaxRetries(snap.maxRetries());
        entity.setTimeoutMs(job.getTimeout().toMillis());
        entity.setExecutionSequence(snap.executionSequence());
        entity.setLastError(snap.lastError());
    }

    public List<JobDependencyEntity> toDependencyEntities(Job job) {
        UUID jobUuid = job.getId().value();
        return job.getDependencyIds().stream()
                .map(dep -> new JobDependencyEntity(new JobDependencyId(jobUuid, dep.value())))
                .toList();
    }

    public JobTransitionEntity toTransitionEntity(UUID jobId, JobTransition transition) {
        JobTransitionEntity entity = new JobTransitionEntity();
        entity.setJobId(jobId);
        entity.setFromStatus(transition.fromStatus());
        entity.setToStatus(transition.toStatus());
        entity.setOccurredAt(transition.occurredAt());
        entity.setReason(transition.reason());
        return entity;
    }

    public JobExecutionAttemptEntity toAttemptEntity(UUID jobId, JobExecutionAttempt attempt) {
        JobExecutionAttemptEntity entity = new JobExecutionAttemptEntity();
        entity.setId(UUID.randomUUID());
        entity.setJobId(jobId);
        entity.setAttemptNumber(attempt.attemptNumber());
        entity.setRetry(attempt.retry());
        entity.setWorkerId(attempt.workerId());
        entity.setStartedAt(attempt.startedAt());
        entity.setFinishedAt(attempt.finishedAt());
        entity.setOutcomeStatus(attempt.interrupted() ? "INTERRUPTED" : attempt.outcomeStatus().name());
        entity.setTimedOut(attempt.timedOut());
        entity.setFailureReason(attempt.failureReason());
        entity.setRetryDecision(attempt.retryDecision());
        entity.setNextRetryAt(attempt.nextRetryAt());
        return entity;
    }

    public void updateAttemptEntity(JobExecutionAttemptEntity entity, JobExecutionAttempt attempt) {
        entity.setFinishedAt(attempt.finishedAt());
        entity.setOutcomeStatus(attempt.interrupted() ? "INTERRUPTED" : attempt.outcomeStatus().name());
        entity.setTimedOut(attempt.timedOut());
        entity.setFailureReason(attempt.failureReason());
        entity.setRetryDecision(attempt.retryDecision());
        entity.setNextRetryAt(attempt.nextRetryAt());
    }

    public JobExecutionAttempt toDomainAttempt(JobExecutionAttemptEntity entity) {
        String rawOutcome = entity.getOutcomeStatus();
        boolean interrupted = "INTERRUPTED".equals(rawOutcome);
        JobStatus status;
        if (interrupted) {
            status = entity.getRetryDecision() == RetryDecision.SCHEDULED_RETRY
                    ? JobStatus.WAITING
                    : JobStatus.FAILED;
        } else {
            status = JobStatus.valueOf(rawOutcome);
        }
        Instant finishedAt = entity.getFinishedAt() != null ? entity.getFinishedAt() : entity.getStartedAt();
        return new JobExecutionAttempt(
                entity.getAttemptNumber(),
                entity.isRetry(),
                entity.getWorkerId(),
                entity.getStartedAt(),
                finishedAt,
                status,
                entity.isTimedOut(),
                interrupted,
                entity.getFailureReason(),
                entity.getRetryDecision(),
                entity.getNextRetryAt()
        );
    }

    public JobTransition toDomainTransition(JobTransitionEntity entity) {
        return new JobTransition(
                entity.getFromStatus(),
                entity.getToStatus(),
                entity.getOccurredAt(),
                entity.getReason()
        );
    }

    public Job toDomainJob(
            JobEntity entity,
            List<JobDependencyEntity> dependencies,
            List<JobTransitionEntity> transitions,
            List<JobExecutionAttemptEntity> attempts
    ) {
        Set<JobId> depIds = dependencies.stream()
                .map(d -> new JobId(d.getId().getPrerequisiteId()))
                .collect(Collectors.toSet());

        List<JobTransition> domainTransitions = transitions.stream()
                .map(this::toDomainTransition)
                .toList();

        List<JobExecutionAttempt> domainAttempts = attempts.stream()
                .map(this::toDomainAttempt)
                .toList();

        return Job.reconstitute(new Job.ReconstituteSpec(
                new JobId(entity.getId()),
                entity.getName(),
                entity.getJobType(),
                entity.getPayload(),
                entity.getStatus(),
                entity.getPriority(),
                Duration.ofMillis(entity.getEstimatedDurationMs()),
                entity.getSubmittedAt(),
                entity.getScheduledAt(),
                entity.getDeadline(),
                entity.getStartedAt(),
                entity.getCompletedAt(),
                depIds,
                entity.getRetryCount(),
                entity.getMaxRetries(),
                Duration.ofMillis(entity.getTimeoutMs()),
                entity.getExecutionSequence(),
                entity.getLastError(),
                domainTransitions,
                domainAttempts
        ));
    }
}
