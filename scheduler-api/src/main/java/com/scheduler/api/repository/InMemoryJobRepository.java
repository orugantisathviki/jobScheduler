package com.scheduler.api.repository;

import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobId;
import com.scheduler.core.model.JobStatus;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Thread-safe in-memory {@link JobRepository} used when {@code scheduler.persistence.enabled=false}.
 */
@Repository
@ConditionalOnProperty(name = "scheduler.persistence.enabled", havingValue = "false")
public class InMemoryJobRepository implements JobRepository {

    private final ConcurrentMap<JobId, Job> store = new ConcurrentHashMap<>();
    private final ConcurrentMap<JobId, UUID> owners = new ConcurrentHashMap<>();

    @Override
    public Job save(Job job) {
        store.put(job.getId(), job);
        return job;
    }

    @Override
    public Job save(Job job, UUID ownerId) {
        store.put(job.getId(), job);
        if (ownerId != null) {
            owners.putIfAbsent(job.getId(), ownerId);
        }
        return job;
    }

    @Override
    public Optional<Job> findById(JobId id) {
        return Optional.ofNullable(store.get(id));
    }

    @Override
    public Optional<Job> findByIdForOwner(JobId id, UUID ownerId) {
        if (ownerId == null) {
            return Optional.empty();
        }
        UUID recordedOwner = owners.get(id);
        if (!Objects.equals(ownerId, recordedOwner)) {
            return Optional.empty();
        }
        return Optional.ofNullable(store.get(id));
    }

    @Override
    public Optional<UUID> findOwnerId(JobId id) {
        return Optional.ofNullable(owners.get(id));
    }

    @Override
    public Map<JobId, UUID> findOwnerIds(Collection<JobId> ids) {
        Map<JobId, UUID> result = new HashMap<>();
        for (JobId id : ids) {
            UUID ownerId = owners.get(id);
            if (ownerId != null) {
                result.put(id, ownerId);
            }
        }
        return result;
    }

    @Override
    public boolean areAllOwnedBy(Collection<JobId> ids, UUID ownerId) {
        if (ids.isEmpty()) {
            return true;
        }
        if (ownerId == null) {
            return false;
        }
        for (JobId id : ids) {
            if (!store.containsKey(id) || !Objects.equals(ownerId, owners.get(id))) {
                return false;
            }
        }
        return true;
    }

    @Override
    public List<Job> findAll(JobStatus statusFilter, String jobTypeFilter) {
        return store.values().stream()
                .filter(job -> statusFilter == null || job.getStatus() == statusFilter)
                .filter(job -> jobTypeFilter == null || jobTypeFilter.isBlank()
                        || job.getJobType().equalsIgnoreCase(jobTypeFilter.trim()))
                .sorted(Comparator.comparing(Job::getSubmittedAt).reversed()
                        .thenComparing(job -> job.getId().value()))
                .toList();
    }

    @Override
    public List<Job> findAllForOwner(JobStatus statusFilter, String jobTypeFilter, UUID ownerId) {
        if (ownerId == null) {
            return List.of();
        }
        return store.values().stream()
                .filter(job -> Objects.equals(ownerId, owners.get(job.getId())))
                .filter(job -> statusFilter == null || job.getStatus() == statusFilter)
                .filter(job -> jobTypeFilter == null || jobTypeFilter.isBlank()
                        || job.getJobType().equalsIgnoreCase(jobTypeFilter.trim()))
                .sorted(Comparator.comparing(Job::getSubmittedAt).reversed()
                        .thenComparing(job -> job.getId().value()))
                .toList();
    }

    @Override
    public JobStatusSummary summarizeByStatus() {
        return aggregate(store.values());
    }

    @Override
    public JobStatusSummary summarizeByStatusForOwner(UUID ownerId) {
        if (ownerId == null) {
            return JobStatusSummary.empty();
        }
        return aggregate(store.values().stream()
                .filter(job -> Objects.equals(ownerId, owners.get(job.getId())))
                .toList());
    }

    private static JobStatusSummary aggregate(Collection<Job> jobs) {
        EnumMap<JobStatus, Long> counts = new EnumMap<>(JobStatus.class);
        long total = 0L;
        for (Job job : jobs) {
            JobStatus status = job.getStatus();
            counts.merge(status, 1L, Long::sum);
            total++;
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

    @Override
    public void deleteById(JobId id, Instant deletedAt) {
        store.remove(id);
        owners.remove(id);
    }
}
