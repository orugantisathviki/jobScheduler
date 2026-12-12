package com.scheduler.api.persistence;

import com.scheduler.api.exception.JobConflictException;
import com.scheduler.api.persistence.entity.JobDependencyEntity;
import com.scheduler.api.persistence.entity.JobEntity;
import com.scheduler.api.persistence.entity.JobExecutionAttemptEntity;
import com.scheduler.api.persistence.entity.JobTransitionEntity;
import com.scheduler.api.persistence.jpa.JobDependencyJpaRepository;
import com.scheduler.api.persistence.jpa.JobExecutionAttemptJpaRepository;
import com.scheduler.api.persistence.jpa.JobJpaRepository;
import com.scheduler.api.persistence.jpa.JobTransitionJpaRepository;
import com.scheduler.api.repository.JobRepository;
import com.scheduler.core.exception.InvalidDependencyException;
import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobId;
import com.scheduler.core.model.JobStatus;
import com.scheduler.core.model.JobTransition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * PostgreSQL-backed {@link JobRepository} adapter using Spring Data JPA and batch queries
 * to avoid N+1 fetches while keeping soft-deleted audit history intact.
 */
@Repository
@Primary
@ConditionalOnProperty(name = "scheduler.persistence.enabled", havingValue = "true", matchIfMissing = true)
public class PostgresJobRepository implements JobRepository {

    private final JobJpaRepository jobJpaRepository;
    private final JobDependencyJpaRepository dependencyJpaRepository;
    private final JobExecutionAttemptJpaRepository attemptJpaRepository;
    private final JobTransitionJpaRepository transitionJpaRepository;
    private final JobEntityMapper mapper;

    public PostgresJobRepository(
            JobJpaRepository jobJpaRepository,
            JobDependencyJpaRepository dependencyJpaRepository,
            JobExecutionAttemptJpaRepository attemptJpaRepository,
            JobTransitionJpaRepository transitionJpaRepository,
            JobEntityMapper mapper
    ) {
        this.jobJpaRepository = jobJpaRepository;
        this.dependencyJpaRepository = dependencyJpaRepository;
        this.attemptJpaRepository = attemptJpaRepository;
        this.transitionJpaRepository = transitionJpaRepository;
        this.mapper = mapper;
    }

    @Override
    @Transactional
    public Job save(Job job) {
        UUID jobId = job.getId().value();
        Optional<JobEntity> existingOpt = jobJpaRepository.findByIdAndDeletedAtIsNull(jobId);

        if (existingOpt.isEmpty()) {
            JobEntity created = mapper.toNewEntity(job);
            jobJpaRepository.saveAndFlush(created);

            List<JobDependencyEntity> deps = mapper.toDependencyEntities(job);
            if (!deps.isEmpty()) {
                dependencyJpaRepository.saveAll(deps);
            }
            List<JobTransition> transitions = job.getTransitions();
            if (!transitions.isEmpty()) {
                List<JobTransitionEntity> transitionEntities = transitions.stream()
                        .map(t -> mapper.toTransitionEntity(jobId, t))
                        .toList();
                transitionJpaRepository.saveAll(transitionEntities);
            }
            return job;
        }

        JobEntity managed = existingOpt.get();
        mapper.applySnapshot(job, managed);
        try {
            jobJpaRepository.saveAndFlush(managed);
        } catch (ObjectOptimisticLockingFailureException ex) {
            throw new JobConflictException("Concurrent modification detected for job " + jobId);
        }
        return job;
    }

    @Override
    @Transactional
    public Job saveAfterTransition(Job job) {
        save(job);
        List<JobTransition> transitions = job.getTransitions();
        if (!transitions.isEmpty()) {
            transitionJpaRepository.saveAndFlush(
                    mapper.toTransitionEntity(job.getId().value(), transitions.getLast()));
        }
        return job;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<Job> findById(JobId id) {
        UUID jobId = id.value();
        Optional<JobEntity> entityOpt = jobJpaRepository.findByIdAndDeletedAtIsNull(jobId);
        if (entityOpt.isEmpty()) {
            return Optional.empty();
        }
        List<JobDependencyEntity> deps = dependencyJpaRepository.findByIdJobId(jobId);
        List<JobTransitionEntity> transitions = transitionJpaRepository.findByJobIdOrderByOccurredAtAscIdAsc(jobId);
        List<JobExecutionAttemptEntity> attempts = attemptJpaRepository.findByJobIdOrderByAttemptNumberAsc(jobId);
        return Optional.of(mapper.toDomainJob(entityOpt.get(), deps, transitions, attempts));
    }

    @Override
    @Transactional(readOnly = true)
    public List<Job> findAll(JobStatus statusFilter, String jobTypeFilter) {
        return findFilteredPage(statusFilter, jobTypeFilter, Pageable.unpaged());
    }

    @Override
    @Transactional(readOnly = true)
    public List<Job> findAll(JobStatus statusFilter, String jobTypeFilter, int page, int size) {
        Sort sort = Sort.by(Sort.Order.desc("submittedAt"), Sort.Order.asc("id"));
        PageRequest pageRequest = PageRequest.of(Math.max(0, page), Math.max(1, size), sort);
        return findFilteredPage(statusFilter, jobTypeFilter, pageRequest);
    }

    private List<Job> findFilteredPage(JobStatus statusFilter, String jobTypeFilter, Pageable pageable) {
        String normalizedType = (jobTypeFilter == null || jobTypeFilter.isBlank()) ? null : jobTypeFilter.trim();
        Pageable effectivePageable = pageable.isPaged()
                ? pageable
                : PageRequest.of(0, 1000, Sort.by(Sort.Order.desc("submittedAt"), Sort.Order.asc("id")));
        Page<JobEntity> pageResult;
        if (statusFilter != null && normalizedType != null) {
            pageResult = jobJpaRepository.findByDeletedAtIsNullAndStatusAndJobTypeIgnoreCase(
                    statusFilter, normalizedType, effectivePageable);
        } else if (statusFilter != null) {
            pageResult = jobJpaRepository.findByDeletedAtIsNullAndStatus(statusFilter, effectivePageable);
        } else if (normalizedType != null) {
            pageResult = jobJpaRepository.findByDeletedAtIsNullAndJobTypeIgnoreCase(normalizedType, effectivePageable);
        } else {
            pageResult = jobJpaRepository.findByDeletedAtIsNull(effectivePageable);
        }
        List<JobEntity> entities = pageResult.getContent();
        if (entities.isEmpty()) {
            return List.of();
        }

        List<UUID> jobIds = entities.stream().map(JobEntity::getId).toList();
        Map<UUID, List<JobDependencyEntity>> depsByJob = dependencyJpaRepository.findByIdJobIdIn(jobIds)
                .stream()
                .collect(Collectors.groupingBy(d -> d.getId().getJobId()));
        Map<UUID, List<JobTransitionEntity>> transitionsByJob = transitionJpaRepository
                .findByJobIdInOrderByOccurredAtAscIdAsc(jobIds)
                .stream()
                .collect(Collectors.groupingBy(JobTransitionEntity::getJobId));
        Map<UUID, List<JobExecutionAttemptEntity>> attemptsByJob = attemptJpaRepository
                .findByJobIdInOrderByAttemptNumberAsc(jobIds)
                .stream()
                .collect(Collectors.groupingBy(JobExecutionAttemptEntity::getJobId));

        return entities.stream()
                .map(entity -> mapper.toDomainJob(
                        entity,
                        depsByJob.getOrDefault(entity.getId(), List.of()),
                        transitionsByJob.getOrDefault(entity.getId(), List.of()),
                        attemptsByJob.getOrDefault(entity.getId(), List.of())
                ))
                .toList();
    }

    @Override
    @Transactional
    public void deleteById(JobId id, Instant deletedAt) {
        UUID jobId = id.value();
        if (dependencyJpaRepository.existsActiveNonTerminalDependent(jobId)) {
            throw new InvalidDependencyException(
                    "Cannot delete job %s while active non-terminal dependent jobs exist".formatted(jobId));
        }
        int updated = jobJpaRepository.softDeleteIfNotRunning(jobId, deletedAt);
        if (updated == 0 && jobJpaRepository.findByIdAndDeletedAtIsNull(jobId).isPresent()) {
            throw new JobConflictException("Cannot delete job " + jobId + " while it is RUNNING");
        }
    }
}
