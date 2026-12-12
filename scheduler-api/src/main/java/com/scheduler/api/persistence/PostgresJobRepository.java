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
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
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
        return save(job, null);
    }

    @Override
    @Transactional
    public Job save(Job job, UUID ownerId) {
        UUID jobId = job.getId().value();
        Optional<JobEntity> existingOpt = jobJpaRepository.findByIdAndDeletedAtIsNull(jobId);

        if (existingOpt.isEmpty()) {
            JobEntity created = mapper.toNewEntity(job);
            created.setOwnerId(ownerId);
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
        return entityOpt.map(entity -> hydrateSingle(jobId, entity));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<Job> findByIdForOwner(JobId id, UUID ownerId) {
        if (ownerId == null) {
            return Optional.empty();
        }
        UUID jobId = id.value();
        Optional<JobEntity> entityOpt = jobJpaRepository.findByIdAndOwnerIdAndDeletedAtIsNull(jobId, ownerId);
        return entityOpt.map(entity -> hydrateSingle(jobId, entity));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<UUID> findOwnerId(JobId id) {
        return jobJpaRepository.findByIdAndDeletedAtIsNull(id.value())
                .map(JobEntity::getOwnerId);
    }

    @Override
    @Transactional(readOnly = true)
    public Map<JobId, UUID> findOwnerIds(Collection<JobId> ids) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<UUID> rawIds = ids.stream().map(JobId::value).toList();
        Map<JobId, UUID> result = new HashMap<>();
        for (JobEntity entity : jobJpaRepository.findAllById(rawIds)) {
            if (entity.getDeletedAt() == null && entity.getOwnerId() != null) {
                result.put(new JobId(entity.getId()), entity.getOwnerId());
            }
        }
        return result;
    }

    @Override
    @Transactional(readOnly = true)
    public boolean areAllOwnedBy(Collection<JobId> ids, UUID ownerId) {
        if (ids.isEmpty()) {
            return true;
        }
        if (ownerId == null) {
            return false;
        }
        List<UUID> distinctIds = ids.stream().map(JobId::value).distinct().toList();
        long ownedCount = jobJpaRepository.countByIdInAndOwnerIdAndDeletedAtIsNull(distinctIds, ownerId);
        return ownedCount == distinctIds.size();
    }

    private Job hydrateSingle(UUID jobId, JobEntity entity) {
        List<JobDependencyEntity> deps = dependencyJpaRepository.findByIdJobId(jobId);
        List<JobTransitionEntity> transitions = transitionJpaRepository.findByJobIdOrderByOccurredAtAscIdAsc(jobId);
        List<JobExecutionAttemptEntity> attempts = attemptJpaRepository.findByJobIdOrderByAttemptNumberAsc(jobId);
        return mapper.toDomainJob(entity, deps, transitions, attempts);
    }

    @Override
    @Transactional(readOnly = true)
    public List<Job> findAll(JobStatus statusFilter, String jobTypeFilter) {
        return fetchFilteredPage(statusFilter, jobTypeFilter, null, Pageable.unpaged()).content();
    }

    @Override
    @Transactional(readOnly = true)
    public List<Job> findAll(JobStatus statusFilter, String jobTypeFilter, int page, int size) {
        return findAllPaged(statusFilter, jobTypeFilter, page, size).content();
    }

    @Override
    @Transactional(readOnly = true)
    public PagedJobs findAllPaged(JobStatus statusFilter, String jobTypeFilter, int page, int size) {
        Sort sort = Sort.by(Sort.Order.desc("submittedAt"), Sort.Order.asc("id"));
        PageRequest pageRequest = PageRequest.of(Math.max(0, page), Math.max(1, size), sort);
        return fetchFilteredPage(statusFilter, jobTypeFilter, null, pageRequest);
    }

    @Override
    @Transactional(readOnly = true)
    public List<Job> findAllForOwner(JobStatus statusFilter, String jobTypeFilter, UUID ownerId) {
        if (ownerId == null) {
            return List.of();
        }
        return fetchFilteredPage(statusFilter, jobTypeFilter, ownerId, Pageable.unpaged()).content();
    }

    @Override
    @Transactional(readOnly = true)
    public List<Job> findAllForOwner(JobStatus statusFilter, String jobTypeFilter, UUID ownerId, int page, int size) {
        return findAllPagedForOwner(statusFilter, jobTypeFilter, ownerId, page, size).content();
    }

    @Override
    @Transactional(readOnly = true)
    public PagedJobs findAllPagedForOwner(
            JobStatus statusFilter,
            String jobTypeFilter,
            UUID ownerId,
            int page,
            int size
    ) {
        int safePage = Math.max(0, page);
        int safeSize = Math.max(1, size);
        if (ownerId == null) {
            return new PagedJobs(List.of(), safePage, safeSize, 0L, 0, safePage == 0, true);
        }
        Sort sort = Sort.by(Sort.Order.desc("submittedAt"), Sort.Order.asc("id"));
        PageRequest pageRequest = PageRequest.of(safePage, safeSize, sort);
        return fetchFilteredPage(statusFilter, jobTypeFilter, ownerId, pageRequest);
    }

    @Override
    @Transactional(readOnly = true)
    public JobStatusSummary summarizeByStatus() {
        return toStatusSummary(jobJpaRepository.countByStatusSystemWide());
    }

    @Override
    @Transactional(readOnly = true)
    public JobStatusSummary summarizeByStatusForOwner(UUID ownerId) {
        if (ownerId == null) {
            return JobStatusSummary.empty();
        }
        return toStatusSummary(jobJpaRepository.countByStatusForOwner(ownerId));
    }

    private static JobStatusSummary toStatusSummary(List<JobJpaRepository.StatusCountProjection> rows) {
        EnumMap<JobStatus, Long> counts = new EnumMap<>(JobStatus.class);
        long total = 0L;
        for (JobJpaRepository.StatusCountProjection row : rows) {
            if (row.getStatus() != null) {
                long count = Math.max(0L, row.getCount());
                counts.put(row.getStatus(), count);
                total += count;
            }
        }
        return new JobStatusSummary(
                total,
                counts.getOrDefault(JobStatus.CREATED, 0L),
                counts.getOrDefault(JobStatus.WAITING, 0L),
                counts.getOrDefault(JobStatus.READY, 0L),
                counts.getOrDefault(JobStatus.RUNNING, 0L),
                counts.getOrDefault(JobStatus.COMPLETED, 0L),
                counts.getOrDefault(JobStatus.FAILED, 0L),
                counts.getOrDefault(JobStatus.CANCELLED, 0L)
        );
    }

    private PagedJobs fetchFilteredPage(JobStatus statusFilter, String jobTypeFilter, UUID ownerId, Pageable pageable) {
        String normalizedType = (jobTypeFilter == null || jobTypeFilter.isBlank()) ? null : jobTypeFilter.trim();
        Pageable effectivePageable = pageable.isPaged()
                ? pageable
                : PageRequest.of(0, 1000, Sort.by(Sort.Order.desc("submittedAt"), Sort.Order.asc("id")));
        Page<JobEntity> pageResult;
        if (ownerId != null) {
            if (statusFilter != null && normalizedType != null) {
                pageResult = jobJpaRepository.findByDeletedAtIsNullAndOwnerIdAndStatusAndJobTypeIgnoreCase(
                        ownerId, statusFilter, normalizedType, effectivePageable);
            } else if (statusFilter != null) {
                pageResult = jobJpaRepository.findByDeletedAtIsNullAndOwnerIdAndStatus(
                        ownerId, statusFilter, effectivePageable);
            } else if (normalizedType != null) {
                pageResult = jobJpaRepository.findByDeletedAtIsNullAndOwnerIdAndJobTypeIgnoreCase(
                        ownerId, normalizedType, effectivePageable);
            } else {
                pageResult = jobJpaRepository.findByDeletedAtIsNullAndOwnerId(ownerId, effectivePageable);
            }
        } else if (statusFilter != null && normalizedType != null) {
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
            return new PagedJobs(
                    List.of(),
                    effectivePageable.getPageNumber(),
                    effectivePageable.getPageSize(),
                    pageResult.getTotalElements(),
                    pageResult.getTotalPages(),
                    pageResult.isFirst(),
                    pageResult.isLast()
            );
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

        List<Job> domainJobs = entities.stream()
                .map(entity -> mapper.toDomainJob(
                        entity,
                        depsByJob.getOrDefault(entity.getId(), List.of()),
                        transitionsByJob.getOrDefault(entity.getId(), List.of()),
                        attemptsByJob.getOrDefault(entity.getId(), List.of())
                ))
                .toList();
        return new PagedJobs(
                domainJobs,
                effectivePageable.getPageNumber(),
                effectivePageable.getPageSize(),
                pageResult.getTotalElements(),
                pageResult.getTotalPages(),
                pageResult.isFirst(),
                pageResult.isLast()
        );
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
