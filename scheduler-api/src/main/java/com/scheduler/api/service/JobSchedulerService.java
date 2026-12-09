package com.scheduler.api.service;

import com.scheduler.api.config.SchedulerEngineConfig;
import com.scheduler.api.config.SchedulerProperties;
import com.scheduler.api.dto.CreateJobRequest;
import com.scheduler.api.dto.JobExecutionAttemptResponse;
import com.scheduler.api.dto.JobResponse;
import com.scheduler.api.dto.QueueSnapshotResponse;
import com.scheduler.api.dto.SchedulerMetricsResponse;
import com.scheduler.api.dto.SwitchPolicyRequest;
import com.scheduler.api.dto.UpdateJobRequest;
import com.scheduler.api.dto.WorkerSnapshotResponse;
import com.scheduler.api.dto.WorkersOverviewResponse;
import com.scheduler.api.exception.JobConflictException;
import com.scheduler.api.exception.JobNotFoundException;
import com.scheduler.api.persistence.JpaJobPersistenceAdapter;
import com.scheduler.api.repository.JobRepository;
import com.scheduler.core.execution.JobExecutionEngine;
import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobId;
import com.scheduler.core.model.JobStatus;
import com.scheduler.core.policy.HybridPolicyConfig;
import com.scheduler.core.policy.HybridSchedulingPolicy;
import com.scheduler.core.policy.SchedulingPolicy;
import com.scheduler.core.policy.SchedulingPolicyType;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Service layer coordinating REST operations, validation, persistence, and {@link JobExecutionEngine}.
 */
@Service
public class JobSchedulerService {

    private final JobExecutionEngine engine;
    private final JobRepository jobRepository;
    private final Clock clock;
    private final SchedulerProperties properties;
    private final ObjectProvider<JpaJobPersistenceAdapter> persistenceAdapterProvider;

    public JobSchedulerService(
            JobExecutionEngine engine,
            JobRepository jobRepository,
            Clock clock,
            SchedulerProperties properties,
            ObjectProvider<JpaJobPersistenceAdapter> persistenceAdapterProvider
    ) {
        this.engine = Objects.requireNonNull(engine, "engine must not be null");
        this.jobRepository = Objects.requireNonNull(jobRepository, "jobRepository must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.persistenceAdapterProvider = persistenceAdapterProvider;
    }

    public JobResponse createJob(CreateJobRequest request) {
        Instant now = clock.instant();
        Job.Builder builder = Job.builder(request.name().trim(), request.jobType().trim())
                .submittedAt(now);

        if (request.payload() != null) {
            builder.payload(request.payload());
        }
        if (request.priority() != null) {
            builder.priority(request.priority());
        }
        if (request.estimatedDurationMs() != null) {
            builder.estimatedDuration(Duration.ofMillis(request.estimatedDurationMs()));
        }
        if (request.scheduledAt() != null) {
            builder.scheduledAt(request.scheduledAt());
        }
        if (request.deadline() != null) {
            builder.deadline(request.deadline());
        }
        if (request.maxRetries() != null) {
            builder.maxRetries(request.maxRetries());
        }
        if (request.timeoutMs() != null) {
            builder.timeout(Duration.ofMillis(request.timeoutMs()));
        }
        if (request.dependencyIds() != null) {
            for (UUID depUuid : request.dependencyIds()) {
                builder.addDependency(new JobId(depUuid));
            }
        }

        Job job = builder.build();
        engine.submit(job, jobRepository::save);
        return JobResponse.from(job);
    }

    public List<JobResponse> listJobs(JobStatus status, String jobType, Integer page, Integer size) {
        List<Job> jobs = (page != null || size != null)
                ? jobRepository.findAll(status, jobType, page != null ? page : 0, size != null ? size : 50)
                : jobRepository.findAll(status, jobType);
        return jobs.stream()
                .map(JobResponse::from)
                .toList();
    }

    public JobResponse getJob(UUID rawJobId) {
        Job job = findRequiredJob(new JobId(rawJobId));
        return JobResponse.from(job);
    }

    public JobResponse updateJob(UUID rawJobId, UpdateJobRequest request) {
        JobId jobId = new JobId(rawJobId);
        Job job = findRequiredJob(jobId);

        Instant scheduledAt = request.scheduledAt() != null ? request.scheduledAt() : job.getScheduledAt();
        job.updatePendingConfiguration(
                request.name().trim(),
                request.payload(),
                request.priority(),
                Duration.ofMillis(request.estimatedDurationMs()),
                scheduledAt,
                request.deadline(),
                request.maxRetries(),
                Duration.ofMillis(request.timeoutMs())
        );

        if (job.getStatus() == JobStatus.READY) {
            engine.rebalanceQueue();
        } else if (job.getStatus() == JobStatus.WAITING) {
            engine.triggerScheduleCheck();
        }
        jobRepository.save(job);
        return JobResponse.from(job);
    }

    public void deleteJob(UUID rawJobId) {
        JobId jobId = new JobId(rawJobId);
        Job job = findRequiredJob(jobId);
        if (job.getStatus() == JobStatus.RUNNING) {
            throw new JobConflictException("Cannot delete a running job; cancel it first: " + jobId);
        }
        jobRepository.deleteById(jobId, clock.instant());
        try {
            engine.deleteJob(jobId);
        } catch (IllegalStateException ex) {
            throw new JobConflictException(ex.getMessage());
        }
    }

    public JobResponse retryJob(UUID rawJobId, String reason) {
        JobId jobId = new JobId(rawJobId);
        findRequiredJob(jobId);
        engine.retryJob(jobId, reason, jobRepository::saveAfterTransition);
        Job job = findRequiredJob(jobId);
        return JobResponse.from(job);
    }

    public JobResponse cancelJob(UUID rawJobId, String reason) {
        JobId jobId = new JobId(rawJobId);
        Job job = findRequiredJob(jobId);
        boolean cancelled = engine.cancel(jobId, reason);
        if (!cancelled) {
            throw new JobConflictException(
                    "Job %s cannot be cancelled from terminal status %s".formatted(jobId, job.getStatus()));
        }
        return JobResponse.from(job);
    }

    public List<JobExecutionAttemptResponse> getJobExecutions(UUID rawJobId) {
        JobId jobId = new JobId(rawJobId);
        findRequiredJob(jobId);
        return engine.executionHistory(jobId).stream()
                .map(JobExecutionAttemptResponse::from)
                .toList();
    }

    public QueueSnapshotResponse getQueueSnapshot() {
        List<JobResponse> queued = engine.queuedJobsSnapshot().stream()
                .map(JobResponse::from)
                .toList();
        return new QueueSnapshotResponse(
                engine.activePolicyType(),
                queued.size(),
                clock.instant(),
                queued
        );
    }

    public WorkersOverviewResponse getWorkersOverview() {
        int total = engine.totalWorkerCount();
        int available = engine.availableWorkerCount();
        int active = engine.activeWorkerCount();
        double utilization = total == 0 ? 0.0 : (double) active / total;
        List<WorkerSnapshotResponse> workers = engine.workerSnapshots().stream()
                .map(WorkerSnapshotResponse::from)
                .toList();
        return new WorkersOverviewResponse(total, available, active, utilization, workers);
    }

    public SchedulerMetricsResponse getMetrics() {
        List<Job> jobs = engine.allJobsSnapshot();
        long created = 0;
        long waiting = 0;
        long ready = 0;
        long running = 0;
        long completed = 0;
        long failed = 0;
        long cancelled = 0;
        long waitTimeTotalMs = 0;
        long startedCount = 0;

        for (Job job : jobs) {
            Job.JobSnapshot snap = job.snapshot();
            switch (snap.status()) {
                case CREATED -> created++;
                case WAITING -> waiting++;
                case READY -> ready++;
                case RUNNING -> running++;
                case COMPLETED -> completed++;
                case FAILED -> failed++;
                case CANCELLED -> cancelled++;
            }
            if (snap.startedAt() != null) {
                Instant origin = snap.scheduledAt().isAfter(snap.submittedAt())
                        ? snap.scheduledAt()
                        : snap.submittedAt();
                long waitMs = Math.max(0L, Duration.between(origin, snap.startedAt()).toMillis());
                waitTimeTotalMs += waitMs;
                startedCount++;
            }
        }

        double avgWaitMs = startedCount == 0 ? 0.0 : (double) waitTimeTotalMs / startedCount;
        Instant now = clock.instant();
        double elapsedSeconds = engine.engineStartedAt()
                .map(start -> Math.max(0.001, Duration.between(start, now).toMillis() / 1000.0))
                .orElse(0.0);
        double throughput = elapsedSeconds > 0.0 ? completed / elapsedSeconds : 0.0;

        int totalWorkers = engine.totalWorkerCount();
        int activeWorkers = engine.activeWorkerCount();
        double utilization = totalWorkers == 0 ? 0.0 : (double) activeWorkers / totalWorkers;

        return new SchedulerMetricsResponse(
                engine.activePolicyType(),
                jobs.size(),
                created + waiting + ready,
                created,
                waiting,
                ready,
                running,
                completed,
                failed,
                cancelled,
                avgWaitMs,
                throughput,
                totalWorkers,
                activeWorkers,
                utilization
        );
    }

    public SchedulingPolicyType switchPolicy(SwitchPolicyRequest request) {
        SchedulingPolicy policy;
        HybridPolicyConfig hybridConfig = HybridPolicyConfig.defaults();
        if (request.policy() == SchedulingPolicyType.HYBRID && hasCustomHybridWeights(request)) {
            hybridConfig = new HybridPolicyConfig(
                    request.priorityWeight() != null ? request.priorityWeight() : hybridConfig.priorityWeight(),
                    request.agingRatePerSecond() != null ? request.agingRatePerSecond() : hybridConfig.agingRatePerSecond(),
                    request.deadlineUrgencyWeight() != null
                            ? request.deadlineUrgencyWeight()
                            : hybridConfig.deadlineUrgencyWeight(),
                    request.deadlineWindowMs() != null
                            ? Duration.ofMillis(request.deadlineWindowMs())
                            : hybridConfig.deadlineWindow()
            );
            policy = new HybridSchedulingPolicy(hybridConfig);
        } else {
            policy = SchedulerEngineConfig.resolvePolicy(request.policy());
        }
        engine.switchSchedulingPolicy(policy);
        JpaJobPersistenceAdapter adapter = persistenceAdapterProvider.getIfAvailable();
        if (adapter != null) {
            adapter.saveSchedulerConfig(
                    policy.type(),
                    hybridConfig,
                    properties.getWorkerCount(),
                    properties.getFailurePolicy(),
                    clock.instant()
            );
        }
        return engine.activePolicyType();
    }

    private static boolean hasCustomHybridWeights(SwitchPolicyRequest request) {
        return request.priorityWeight() != null
                || request.agingRatePerSecond() != null
                || request.deadlineUrgencyWeight() != null
                || request.deadlineWindowMs() != null;
    }

    private Job findRequiredJob(JobId jobId) {
        return engine.findJob(jobId)
                .or(() -> jobRepository.findById(jobId))
                .orElseThrow(() -> new JobNotFoundException(jobId));
    }
}
