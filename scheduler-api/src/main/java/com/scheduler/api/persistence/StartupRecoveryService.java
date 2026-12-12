package com.scheduler.api.persistence;

import com.scheduler.api.config.SchedulerEngineConfig;
import com.scheduler.api.persistence.entity.JobDependencyEntity;
import com.scheduler.api.persistence.entity.JobEntity;
import com.scheduler.api.persistence.entity.JobExecutionAttemptEntity;
import com.scheduler.api.persistence.entity.JobTransitionEntity;
import com.scheduler.api.persistence.entity.SchedulerConfigEntity;
import com.scheduler.api.persistence.jpa.JobDependencyJpaRepository;
import com.scheduler.api.persistence.jpa.JobExecutionAttemptJpaRepository;
import com.scheduler.api.persistence.jpa.JobJpaRepository;
import com.scheduler.api.persistence.jpa.JobTransitionJpaRepository;
import com.scheduler.api.persistence.jpa.SchedulerConfigJpaRepository;
import com.scheduler.core.execution.JobExecutionEngine;
import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobStatus;
import com.scheduler.core.model.RetryDecision;
import com.scheduler.core.policy.HybridPolicyConfig;
import com.scheduler.core.policy.HybridSchedulingPolicy;
import com.scheduler.core.policy.SchedulingPolicy;
import com.scheduler.core.policy.SchedulingPolicyType;
import com.scheduler.core.retry.FailureCategory;
import com.scheduler.core.retry.RetryPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Reconciles persisted PostgreSQL state and orphaned {@code RUNNING} jobs upon startup
 * BEFORE {@link JobExecutionEngine#start()} begins dispatching work.
 */
@Service
@ConditionalOnProperty(name = "scheduler.persistence.enabled", havingValue = "true", matchIfMissing = true)
public class StartupRecoveryService {

    private static final Logger log = LoggerFactory.getLogger(StartupRecoveryService.class);
    public static final String CRASH_INTERRUPTION_REASON = "Execution interrupted by application restart";

    private final JobJpaRepository jobJpaRepository;
    private final JobDependencyJpaRepository dependencyJpaRepository;
    private final JobExecutionAttemptJpaRepository attemptJpaRepository;
    private final JobTransitionJpaRepository transitionJpaRepository;
    private final SchedulerConfigJpaRepository configJpaRepository;
    private final JobEntityMapper mapper;
    private final JobExecutionEngine engine;
    private final RetryPolicy retryPolicy;
    private final Clock clock;
    private final TransactionOperations transactionOperations;

    public StartupRecoveryService(
            JobJpaRepository jobJpaRepository,
            JobDependencyJpaRepository dependencyJpaRepository,
            JobExecutionAttemptJpaRepository attemptJpaRepository,
            JobTransitionJpaRepository transitionJpaRepository,
            SchedulerConfigJpaRepository configJpaRepository,
            JobEntityMapper mapper,
            JobExecutionEngine engine,
            RetryPolicy retryPolicy,
            Clock clock
    ) {
        this(
                jobJpaRepository,
                dependencyJpaRepository,
                attemptJpaRepository,
                transitionJpaRepository,
                configJpaRepository,
                mapper,
                engine,
                retryPolicy,
                clock,
                TransactionOperations.withoutTransaction()
        );
    }

    @Autowired
    public StartupRecoveryService(
            JobJpaRepository jobJpaRepository,
            JobDependencyJpaRepository dependencyJpaRepository,
            JobExecutionAttemptJpaRepository attemptJpaRepository,
            JobTransitionJpaRepository transitionJpaRepository,
            SchedulerConfigJpaRepository configJpaRepository,
            JobEntityMapper mapper,
            JobExecutionEngine engine,
            RetryPolicy retryPolicy,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {
        this(
                jobJpaRepository,
                dependencyJpaRepository,
                attemptJpaRepository,
                transitionJpaRepository,
                configJpaRepository,
                mapper,
                engine,
                retryPolicy,
                clock,
                new TransactionTemplate(transactionManager)
        );
    }

    private StartupRecoveryService(
            JobJpaRepository jobJpaRepository,
            JobDependencyJpaRepository dependencyJpaRepository,
            JobExecutionAttemptJpaRepository attemptJpaRepository,
            JobTransitionJpaRepository transitionJpaRepository,
            SchedulerConfigJpaRepository configJpaRepository,
            JobEntityMapper mapper,
            JobExecutionEngine engine,
            RetryPolicy retryPolicy,
            Clock clock,
            TransactionOperations transactionOperations
    ) {
        this.jobJpaRepository = jobJpaRepository;
        this.dependencyJpaRepository = dependencyJpaRepository;
        this.attemptJpaRepository = attemptJpaRepository;
        this.transitionJpaRepository = transitionJpaRepository;
        this.configJpaRepository = configJpaRepository;
        this.mapper = mapper;
        this.engine = engine;
        this.retryPolicy = retryPolicy;
        this.clock = clock;
        this.transactionOperations = transactionOperations;
    }

    public RecoveryReport recover() {
        PreparedRecovery prepared = transactionOperations.execute(status -> recoverDatabaseState());
        if (prepared == null) {
            return new RecoveryReport(0, 0, 0, 0);
        }
        if (!prepared.domainJobs().isEmpty()) {
            // Reconstitute into the in-memory engine ONLY AFTER the database recovery transaction has committed,
            // so any subsequent REQUIRES_NEW promotions or claims see the recovered durable state.
            engine.restoreJobs(prepared.domainJobs());
        }
        return prepared.report();
    }

    private PreparedRecovery recoverDatabaseState() {
        restoreSchedulerConfig();

        List<JobEntity> jobEntities = jobJpaRepository.findAllByDeletedAtIsNullOrderBySubmittedAtDescIdAsc();
        if (jobEntities.isEmpty()) {
            log.info("Startup recovery found no persisted jobs");
            return new PreparedRecovery(List.of(), new RecoveryReport(0, 0, 0, 0));
        }

        Instant now = clock.instant();
        List<UUID> jobIds = jobEntities.stream().map(JobEntity::getId).toList();

        Map<UUID, List<JobDependencyEntity>> depsByJob = dependencyJpaRepository.findByIdJobIdIn(jobIds)
                .stream()
                .collect(Collectors.groupingBy(d -> d.getId().getJobId()));
        Map<UUID, List<JobTransitionEntity>> transitionsByJob = transitionJpaRepository
                .findByJobIdInOrderByOccurredAtAscIdAsc(jobIds)
                .stream()
                .collect(Collectors.groupingBy(JobTransitionEntity::getJobId, Collectors.toCollection(ArrayList::new)));
        Map<UUID, List<JobExecutionAttemptEntity>> attemptsByJob = attemptJpaRepository
                .findByJobIdInOrderByAttemptNumberAsc(jobIds)
                .stream()
                .collect(Collectors.groupingBy(JobExecutionAttemptEntity::getJobId, Collectors.toCollection(ArrayList::new)));

        int recoveredRunning = 0;
        int requeuedRunning = 0;
        int failedRunning = 0;

        for (JobEntity entity : jobEntities) {
            if (entity.getStatus() == JobStatus.RUNNING) {
                recoveredRunning++;
                boolean scheduledRetry = recoverOrphanedRunningJob(
                        entity,
                        attemptsByJob.computeIfAbsent(entity.getId(), ignored -> new ArrayList<>()),
                        transitionsByJob.computeIfAbsent(entity.getId(), ignored -> new ArrayList<>()),
                        now
                );
                if (scheduledRetry) {
                    requeuedRunning++;
                } else {
                    failedRunning++;
                }
            }
        }

        List<Job> domainJobs = jobEntities.stream()
                .map(entity -> mapper.toDomainJob(
                        entity,
                        depsByJob.getOrDefault(entity.getId(), List.of()),
                        transitionsByJob.getOrDefault(entity.getId(), List.of()),
                        attemptsByJob.getOrDefault(entity.getId(), List.of())
                ))
                .toList();

        RecoveryReport report = new RecoveryReport(domainJobs.size(), recoveredRunning, requeuedRunning, failedRunning);
        log.info("Recovery performed totalRestored={} recoveredRunning={} requeuedRunning={} failedRunning={}",
                domainJobs.size(), recoveredRunning, requeuedRunning, failedRunning);
        return new PreparedRecovery(domainJobs, report);
    }

    private record PreparedRecovery(List<Job> domainJobs, RecoveryReport report) {
    }

    private void restoreSchedulerConfig() {
        Optional<SchedulerConfigEntity> configOpt = configJpaRepository.findById(SchedulerConfigEntity.DEFAULT_ID);
        if (configOpt.isEmpty()) {
            return;
        }
        SchedulerConfigEntity config = configOpt.get();
        SchedulingPolicy policy;
        if (config.getSchedulingPolicy() == SchedulingPolicyType.HYBRID) {
            policy = new HybridSchedulingPolicy(new HybridPolicyConfig(
                    config.getPriorityWeight(),
                    config.getAgingRatePerSecond(),
                    config.getDeadlineUrgencyWeight(),
                    Duration.ofMillis(config.getDeadlineWindowMs())
            ));
        } else {
            policy = SchedulerEngineConfig.resolvePolicy(config.getSchedulingPolicy());
        }
        engine.switchSchedulingPolicy(policy);
        log.info("Restored persisted scheduler policy {} from scheduler_config", config.getSchedulingPolicy());
    }

    private boolean recoverOrphanedRunningJob(
            JobEntity entity,
            List<JobExecutionAttemptEntity> attempts,
            List<JobTransitionEntity> transitions,
            Instant now
    ) {
        UUID jobId = entity.getId();
        JobExecutionAttemptEntity unfinishedAttempt = locateUnfinishedAttempt(attempts);

        RetryPolicy.RetryPlan plan = retryPolicy.evaluate(
                entity.getRetryCount(),
                entity.getMaxRetries(),
                FailureCategory.RETRYABLE,
                now
        );

        JobStatus targetStatus;
        String transitionReason;
        if (plan.shouldRetry()) {
            int nextRetryCount = entity.getRetryCount() + 1;
            entity.setRetryCount(nextRetryCount);
            entity.setStatus(JobStatus.WAITING);
            entity.setScheduledAt(plan.nextRetryAt());
            entity.setCompletedAt(null);
            entity.setLastError(CRASH_INTERRUPTION_REASON);
            targetStatus = JobStatus.WAITING;
            transitionReason = "Crash recovery retry #" + nextRetryCount + ": " + CRASH_INTERRUPTION_REASON;
        } else {
            entity.setStatus(JobStatus.FAILED);
            entity.setCompletedAt(now);
            entity.setLastError(CRASH_INTERRUPTION_REASON);
            targetStatus = JobStatus.FAILED;
            transitionReason = CRASH_INTERRUPTION_REASON;
        }

        entity.setExecutionOwner(null);
        entity.setWorkerId(null);
        entity.setLeaseUntil(null);
        jobJpaRepository.saveAndFlush(entity);

        if (unfinishedAttempt != null) {
            unfinishedAttempt.setOutcomeStatus("INTERRUPTED");
            unfinishedAttempt.setFinishedAt(now);
            unfinishedAttempt.setFailureReason(CRASH_INTERRUPTION_REASON);
            unfinishedAttempt.setRetryDecision(plan.decision());
            unfinishedAttempt.setNextRetryAt(plan.nextRetryAt());
            attemptJpaRepository.saveAndFlush(unfinishedAttempt);
        }

        JobTransitionEntity transition = new JobTransitionEntity();
        transition.setJobId(jobId);
        transition.setFromStatus(JobStatus.RUNNING);
        transition.setToStatus(targetStatus);
        transition.setOccurredAt(now);
        transition.setReason(transitionReason);
        transitionJpaRepository.saveAndFlush(transition);
        transitions.add(transition);

        return plan.shouldRetry();
    }

    private static JobExecutionAttemptEntity locateUnfinishedAttempt(List<JobExecutionAttemptEntity> attempts) {
        for (int i = attempts.size() - 1; i >= 0; i--) {
            JobExecutionAttemptEntity candidate = attempts.get(i);
            if (candidate.getFinishedAt() == null || "RUNNING".equals(candidate.getOutcomeStatus())) {
                return candidate;
            }
        }
        return attempts.isEmpty() ? null : attempts.getLast();
    }

    public record RecoveryReport(
            int totalRestored,
            int recoveredRunning,
            int requeuedRunning,
            int failedRunning
    ) {
    }
}
