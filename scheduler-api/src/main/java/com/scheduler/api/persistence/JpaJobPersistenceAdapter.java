package com.scheduler.api.persistence;

import com.scheduler.api.persistence.entity.JobEntity;
import com.scheduler.api.persistence.entity.JobExecutionAttemptEntity;
import com.scheduler.api.persistence.entity.JobTransitionEntity;
import com.scheduler.api.persistence.entity.SchedulerConfigEntity;
import com.scheduler.api.persistence.jpa.JobExecutionAttemptJpaRepository;
import com.scheduler.api.persistence.jpa.JobJpaRepository;
import com.scheduler.api.persistence.jpa.JobTransitionJpaRepository;
import com.scheduler.api.persistence.jpa.SchedulerConfigJpaRepository;
import com.scheduler.core.dependency.DependencyFailurePolicy;
import com.scheduler.core.execution.JobPersistencePort;
import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobExecutionAttempt;
import com.scheduler.core.model.JobStatus;
import com.scheduler.core.model.JobTransition;
import com.scheduler.core.model.RetryDecision;
import com.scheduler.core.policy.HybridPolicyConfig;
import com.scheduler.core.policy.SchedulingPolicyType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * PostgreSQL / JPA implementation of {@link JobPersistencePort}.
 * <p>
 * Executes short, atomic {@code REQUIRES_NEW} transactions for durable execution claims,
 * attempt outcome recording, waiting-to-ready promotions, and cancellations so database
 * transactions are never held open while a {@code JobHandler} runs.
 * <p>
 * Single-instance deployment scope: tracks {@code execution_owner}, {@code worker_id},
 * and {@code lease_until} metadata for observability and crash recovery.
 */
@Component
@ConditionalOnProperty(name = "scheduler.persistence.enabled", havingValue = "true", matchIfMissing = true)
public class JpaJobPersistenceAdapter implements JobPersistencePort {

    private static final Logger log = LoggerFactory.getLogger(JpaJobPersistenceAdapter.class);

    private final JobJpaRepository jobJpaRepository;
    private final JobExecutionAttemptJpaRepository attemptJpaRepository;
    private final JobTransitionJpaRepository transitionJpaRepository;
    private final SchedulerConfigJpaRepository configJpaRepository;
    private final JobEntityMapper mapper;
    private final String instanceId;

    public JpaJobPersistenceAdapter(
            JobJpaRepository jobJpaRepository,
            JobExecutionAttemptJpaRepository attemptJpaRepository,
            JobTransitionJpaRepository transitionJpaRepository,
            SchedulerConfigJpaRepository configJpaRepository,
            JobEntityMapper mapper
    ) {
        this.jobJpaRepository = jobJpaRepository;
        this.attemptJpaRepository = attemptJpaRepository;
        this.transitionJpaRepository = transitionJpaRepository;
        this.configJpaRepository = configJpaRepository;
        this.mapper = mapper;
        this.instanceId = "scheduler-instance-" + UUID.randomUUID();
    }

    public String getInstanceId() {
        return instanceId;
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean tryClaimExecution(Job job, String workerId, int attemptNumber, Instant startedAt) {
        UUID jobId = job.getId().value();
        Instant leaseUntil = startedAt.plus(job.getTimeout());

        int updated = jobJpaRepository.claimReadyJob(jobId, startedAt, instanceId, workerId, leaseUntil);
        if (updated != 1) {
            return false;
        }

        JobExecutionAttemptEntity attemptEntity = new JobExecutionAttemptEntity();
        attemptEntity.setId(UUID.randomUUID());
        attemptEntity.setJobId(jobId);
        attemptEntity.setAttemptNumber(attemptNumber);
        attemptEntity.setRetry(attemptNumber > 1);
        attemptEntity.setWorkerId(workerId);
        attemptEntity.setStartedAt(startedAt);
        attemptEntity.setFinishedAt(null);
        attemptEntity.setOutcomeStatus(JobStatus.RUNNING.name());
        attemptEntity.setTimedOut(false);
        attemptEntity.setFailureReason(null);
        attemptEntity.setRetryDecision(RetryDecision.NOT_APPLICABLE);
        attemptEntity.setNextRetryAt(null);
        attemptJpaRepository.saveAndFlush(attemptEntity);

        JobTransitionEntity transition = new JobTransitionEntity();
        transition.setJobId(jobId);
        transition.setFromStatus(JobStatus.READY);
        transition.setToStatus(JobStatus.RUNNING);
        transition.setOccurredAt(startedAt);
        transition.setReason("Claimed by " + workerId);
        transitionJpaRepository.saveAndFlush(transition);

        return true;
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordExecutionOutcome(Job job, JobExecutionAttempt attempt, List<Job> dependencyAffectedJobs) {
        Job.JobSnapshot snap = job.snapshot();
        UUID jobId = snap.id().value();

        int updated = jobJpaRepository.updateOutcomeFenced(
                jobId,
                snap.executionSequence(),
                snap.status().name(),
                snap.scheduledAt(),
                snap.completedAt(),
                snap.retryCount(),
                snap.lastError()
        );
        if (updated != 1) {
            log.warn("Skipped fenced outcome persistence for job {} attempt #{} (expectedSeq={})",
                    jobId, attempt.attemptNumber(), snap.executionSequence());
            return;
        }

        JobExecutionAttemptEntity attemptEntity = attemptJpaRepository
                .findByJobIdAndAttemptNumber(jobId, attempt.attemptNumber())
                .orElseGet(() -> mapper.toAttemptEntity(jobId, attempt));
        mapper.updateAttemptEntity(attemptEntity, attempt);
        attemptJpaRepository.saveAndFlush(attemptEntity);

        if (!snap.transitions().isEmpty()) {
            JobTransition latest = snap.transitions().getLast();
            transitionJpaRepository.saveAndFlush(mapper.toTransitionEntity(jobId, latest));
        }

        for (Job affected : dependencyAffectedJobs) {
            Job.JobSnapshot depSnap = affected.snapshot();
            UUID depId = depSnap.id().value();
            jobJpaRepository.updateStatusDirect(
                    depId,
                    depSnap.status().name(),
                    depSnap.completedAt(),
                    depSnap.lastError()
            );
            if (!depSnap.transitions().isEmpty()) {
                transitionJpaRepository.saveAndFlush(
                        mapper.toTransitionEntity(depId, depSnap.transitions().getLast()));
            }
        }
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void abortClaimedExecution(
            Job job,
            int attemptNumber,
            Instant startedAt,
            Instant abortedAt,
            String reason
    ) {
        Job.JobSnapshot snap = job.snapshot();
        UUID jobId = snap.id().value();
        JobStatus targetStatus = snap.status() == JobStatus.CANCELLED ? JobStatus.CANCELLED : JobStatus.FAILED;
        Instant completedAt = snap.completedAt() != null ? snap.completedAt() : abortedAt;

        int updated = jobJpaRepository.reconcileAbortedClaim(
                jobId, instanceId, targetStatus.name(), completedAt, reason);
        if (updated != 1) {
            log.warn("No active owned RUNNING claim found to abort for job {}", jobId);
            return;
        }

        JobExecutionAttemptEntity attemptEntity = attemptJpaRepository
                .findByJobIdAndAttemptNumber(jobId, attemptNumber)
                .orElse(null);
        if (attemptEntity != null) {
            attemptEntity.setFinishedAt(abortedAt);
            attemptEntity.setOutcomeStatus(targetStatus.name());
            attemptEntity.setFailureReason(reason);
            attemptEntity.setRetryDecision(RetryDecision.NOT_APPLICABLE);
            attemptJpaRepository.saveAndFlush(attemptEntity);
        }

        JobTransitionEntity transition = new JobTransitionEntity();
        transition.setJobId(jobId);
        transition.setFromStatus(JobStatus.RUNNING);
        transition.setToStatus(targetStatus);
        transition.setOccurredAt(abortedAt);
        transition.setReason(reason);
        transitionJpaRepository.saveAndFlush(transition);
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void persistPromotedJobs(List<Job> promotedJobs) {
        for (Job job : promotedJobs) {
            UUID jobId = job.getId().value();
            int updated = jobJpaRepository.promoteWaitingToReady(jobId);
            if (updated == 1) {
                List<JobTransition> transitions = job.getTransitions();
                if (!transitions.isEmpty()) {
                    transitionJpaRepository.saveAndFlush(mapper.toTransitionEntity(jobId, transitions.getLast()));
                }
            }
        }
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void persistCancellation(Job cancelledJob, List<Job> cascadeCancelled) {
        Job.JobSnapshot snap = cancelledJob.snapshot();
        UUID jobId = snap.id().value();
        if (jobJpaRepository.findByIdAndDeletedAtIsNull(jobId).isEmpty()) {
            return;
        }
        jobJpaRepository.updateStatusDirect(
                jobId,
                snap.status().name(),
                snap.completedAt(),
                snap.lastError()
        );
        if (!snap.transitions().isEmpty()) {
            transitionJpaRepository.saveAndFlush(mapper.toTransitionEntity(jobId, snap.transitions().getLast()));
        }

        for (Job dependent : cascadeCancelled) {
            Job.JobSnapshot depSnap = dependent.snapshot();
            UUID depId = depSnap.id().value();
            jobJpaRepository.updateStatusDirect(
                    depId,
                    depSnap.status().name(),
                    depSnap.completedAt(),
                    depSnap.lastError()
            );
            if (!depSnap.transitions().isEmpty()) {
                transitionJpaRepository.saveAndFlush(
                        mapper.toTransitionEntity(depId, depSnap.transitions().getLast()));
            }
        }
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void persistDependencyEffects(List<Job> affectedDependents) {
        for (Job dependent : affectedDependents) {
            Job.JobSnapshot depSnap = dependent.snapshot();
            UUID depId = depSnap.id().value();
            jobJpaRepository.updateStatusDirect(
                    depId,
                    depSnap.status().name(),
                    depSnap.completedAt(),
                    depSnap.lastError()
            );
            if (!depSnap.transitions().isEmpty()) {
                transitionJpaRepository.saveAndFlush(
                        mapper.toTransitionEntity(depId, depSnap.transitions().getLast()));
            }
        }
    }

    @Transactional
    public void saveSchedulerConfig(
            SchedulingPolicyType policyType,
            HybridPolicyConfig hybridConfig,
            int workerCount,
            DependencyFailurePolicy failurePolicy,
            Instant updatedAt
    ) {
        SchedulerConfigEntity entity = configJpaRepository.findById(SchedulerConfigEntity.DEFAULT_ID)
                .orElseGet(() -> {
                    SchedulerConfigEntity created = new SchedulerConfigEntity();
                    created.setId(SchedulerConfigEntity.DEFAULT_ID);
                    return created;
                });
        entity.setSchedulingPolicy(policyType);
        entity.setPriorityWeight(hybridConfig.priorityWeight());
        entity.setAgingRatePerSecond(hybridConfig.agingRatePerSecond());
        entity.setDeadlineUrgencyWeight(hybridConfig.deadlineUrgencyWeight());
        entity.setDeadlineWindowMs(hybridConfig.deadlineWindow().toMillis());
        entity.setWorkerCount(workerCount);
        entity.setFailurePolicy(failurePolicy);
        entity.setUpdatedAt(updatedAt);
        configJpaRepository.saveAndFlush(entity);
    }

    @Transactional(readOnly = true)
    public Optional<SchedulerConfigEntity> loadSchedulerConfig() {
        return configJpaRepository.findById(SchedulerConfigEntity.DEFAULT_ID);
    }
}
