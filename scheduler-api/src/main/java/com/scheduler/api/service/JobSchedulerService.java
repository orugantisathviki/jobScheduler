package com.scheduler.api.service;

import com.scheduler.api.config.SchedulerEngineConfig;
import com.scheduler.api.config.SchedulerProperties;
import com.scheduler.api.dto.CreateJobRequest;
import com.scheduler.api.dto.JobExecutionAttemptResponse;
import com.scheduler.api.dto.JobResponse;
import com.scheduler.api.dto.JobSummaryResponse;
import com.scheduler.api.dto.PagedResponse;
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
import com.scheduler.api.security.AuthenticatedUser;
import com.scheduler.api.security.CurrentUserProvider;
import com.scheduler.core.exception.InvalidDependencyException;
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
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Service layer coordinating REST operations, validation, ownership authorization, persistence,
 * and {@link JobExecutionEngine}.
 */
@Service
public class JobSchedulerService {

    private final JobExecutionEngine engine;
    private final JobRepository jobRepository;
    private final CurrentUserProvider currentUserProvider;
    private final Clock clock;
    private final SchedulerProperties properties;
    private final ObjectProvider<JpaJobPersistenceAdapter> persistenceAdapterProvider;

    public JobSchedulerService(
            JobExecutionEngine engine,
            JobRepository jobRepository,
            CurrentUserProvider currentUserProvider,
            Clock clock,
            SchedulerProperties properties,
            ObjectProvider<JpaJobPersistenceAdapter> persistenceAdapterProvider
    ) {
        this.engine = Objects.requireNonNull(engine, "engine must not be null");
        this.jobRepository = Objects.requireNonNull(jobRepository, "jobRepository must not be null");
        this.currentUserProvider = Objects.requireNonNull(currentUserProvider, "currentUserProvider must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.persistenceAdapterProvider = persistenceAdapterProvider;
    }

    public JobResponse createJob(CreateJobRequest request) {
        AuthenticatedUser currentUser = currentUserProvider.requireCurrentUser();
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
        if (request.dependencyIds() != null && !request.dependencyIds().isEmpty()) {
            List<JobId> requestedDeps = request.dependencyIds().stream()
                    .distinct()
                    .map(JobId::new)
                    .toList();
            if (!currentUser.isAdmin() && !jobRepository.areAllOwnedBy(requestedDeps, currentUser.userId())) {
                // Uniform error avoids leaking whether unowned dependency UUIDs exist for other accounts.
                throw new InvalidDependencyException(
                        "One or more prerequisite jobs were not found or are not accessible");
            }
            for (JobId depId : requestedDeps) {
                builder.addDependency(depId);
            }
        }

        Job job = builder.build();
        UUID ownerId = currentUser.userId();
        engine.submit(job, j -> jobRepository.save(j, ownerId));
        return JobResponse.from(job, ownerId);
    }

    public List<JobResponse> listJobs(JobStatus status, String jobType, Integer page, Integer size) {
        AuthenticatedUser currentUser = currentUserProvider.requireCurrentUser();
        if (currentUser.isAdmin()) {
            List<Job> jobs = (page != null || size != null)
                    ? jobRepository.findAll(status, jobType, page != null ? page : 0, size != null ? size : 50)
                    : jobRepository.findAll(status, jobType);
            List<JobId> ids = jobs.stream().map(Job::getId).toList();
            Map<JobId, UUID> ownerIds = jobRepository.findOwnerIds(ids);
            return jobs.stream()
                    .map(job -> JobResponse.from(job, ownerIds.get(job.getId())))
                    .toList();
        }

        List<Job> ownedJobs = (page != null || size != null)
                ? jobRepository.findAllForOwner(
                        status, jobType, currentUser.userId(), page != null ? page : 0, size != null ? size : 50)
                : jobRepository.findAllForOwner(status, jobType, currentUser.userId());
        return ownedJobs.stream()
                .map(job -> JobResponse.from(job, currentUser.userId()))
                .toList();
    }

    public PagedResponse<JobResponse> listJobsPaged(JobStatus status, String jobType, int page, int size) {
        if (page < 0) {
            throw new IllegalArgumentException("Page index must be zero or positive");
        }
        if (size < 1 || size > 100) {
            throw new IllegalArgumentException("Page size must be between 1 and 100");
        }

        AuthenticatedUser currentUser = currentUserProvider.requireCurrentUser();
        if (currentUser.isAdmin()) {
            JobRepository.PagedJobs paged = jobRepository.findAllPaged(status, jobType, page, size);
            List<JobId> ids = paged.content().stream().map(Job::getId).toList();
            Map<JobId, UUID> ownerIds = jobRepository.findOwnerIds(ids);
            List<JobResponse> content = paged.content().stream()
                    .map(job -> JobResponse.from(job, ownerIds.get(job.getId())))
                    .toList();
            return new PagedResponse<>(
                    content, paged.page(), paged.size(), paged.totalElements(), paged.totalPages(),
                    paged.first(), paged.last());
        }

        JobRepository.PagedJobs paged = jobRepository.findAllPagedForOwner(
                status, jobType, currentUser.userId(), page, size);
        List<JobResponse> content = paged.content().stream()
                .map(job -> JobResponse.from(job, currentUser.userId()))
                .toList();
        return new PagedResponse<>(
                content, paged.page(), paged.size(), paged.totalElements(), paged.totalPages(),
                paged.first(), paged.last());
    }

    public JobSummaryResponse getJobSummary() {
        AuthenticatedUser currentUser = currentUserProvider.requireCurrentUser();
        JobRepository.JobStatusSummary summary = currentUser.isAdmin()
                ? jobRepository.summarizeByStatus()
                : jobRepository.summarizeByStatusForOwner(currentUser.userId());
        return new JobSummaryResponse(
                summary.totalJobs(),
                summary.created(),
                summary.waiting(),
                summary.ready(),
                summary.running(),
                summary.completed(),
                summary.failed(),
                summary.cancelled()
        );
    }

    public JobResponse getJob(UUID rawJobId) {
        AuthenticatedUser currentUser = currentUserProvider.requireCurrentUser();
        JobId jobId = new JobId(rawJobId);
        Job job = findAccessibleJob(jobId, currentUser);
        return JobResponse.from(job, resolveResponseOwnerId(jobId, currentUser));
    }

    public JobResponse updateJob(UUID rawJobId, UpdateJobRequest request) {
        AuthenticatedUser currentUser = currentUserProvider.requireCurrentUser();
        JobId jobId = new JobId(rawJobId);
        Job job = findAccessibleJob(jobId, currentUser);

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
        return JobResponse.from(job, resolveResponseOwnerId(jobId, currentUser));
    }

    public void deleteJob(UUID rawJobId) {
        AuthenticatedUser currentUser = currentUserProvider.requireCurrentUser();
        JobId jobId = new JobId(rawJobId);
        Job job = findAccessibleJob(jobId, currentUser);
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
        AuthenticatedUser currentUser = currentUserProvider.requireCurrentUser();
        JobId jobId = new JobId(rawJobId);
        findAccessibleJob(jobId, currentUser);
        engine.retryJob(jobId, reason, jobRepository::saveAfterTransition);
        Job job = findAccessibleJob(jobId, currentUser);
        return JobResponse.from(job, resolveResponseOwnerId(jobId, currentUser));
    }

    public JobResponse cancelJob(UUID rawJobId, String reason) {
        AuthenticatedUser currentUser = currentUserProvider.requireCurrentUser();
        JobId jobId = new JobId(rawJobId);
        Job job = findAccessibleJob(jobId, currentUser);
        boolean cancelled = engine.cancel(jobId, reason);
        if (!cancelled) {
            throw new JobConflictException(
                    "Job %s cannot be cancelled from terminal status %s".formatted(jobId, job.getStatus()));
        }
        return JobResponse.from(job, resolveResponseOwnerId(jobId, currentUser));
    }

    public List<JobExecutionAttemptResponse> getJobExecutions(UUID rawJobId) {
        AuthenticatedUser currentUser = currentUserProvider.requireCurrentUser();
        JobId jobId = new JobId(rawJobId);
        Job job = findAccessibleJob(jobId, currentUser);
        return job.getExecutionAttempts().stream()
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

    private Job findAccessibleJob(JobId jobId, AuthenticatedUser currentUser) {
        if (currentUser.isAdmin()) {
            return engine.findJob(jobId)
                    .or(() -> jobRepository.findById(jobId))
                    .orElseThrow(() -> new JobNotFoundException(jobId));
        }
        // Always enforce repository-level ownership BEFORE exposing live engine state.
        Job ownedJob = jobRepository.findByIdForOwner(jobId, currentUser.userId())
                .orElseThrow(() -> new JobNotFoundException(jobId));
        return engine.findJob(jobId).orElse(ownedJob);
    }

    private UUID resolveResponseOwnerId(JobId jobId, AuthenticatedUser currentUser) {
        if (currentUser.isAdmin()) {
            return jobRepository.findOwnerId(jobId).orElse(null);
        }
        return currentUser.userId();
    }
}
