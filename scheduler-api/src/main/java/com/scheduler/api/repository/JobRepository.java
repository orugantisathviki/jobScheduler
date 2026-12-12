package com.scheduler.api.repository;

import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobId;
import com.scheduler.core.model.JobStatus;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Persistence boundary for jobs, implemented in-memory when persistence is disabled
 * and backed by PostgreSQL / Spring Data JPA in production.
 */
public interface JobRepository {

    Job save(Job job);

    default Job save(Job job, UUID ownerId) {
        return save(job);
    }

    default Job saveAfterTransition(Job job) {
        return save(job);
    }

    Optional<Job> findById(JobId id);

    Optional<Job> findByIdForOwner(JobId id, UUID ownerId);

    Optional<UUID> findOwnerId(JobId id);

    Map<JobId, UUID> findOwnerIds(Collection<JobId> ids);

    boolean areAllOwnedBy(Collection<JobId> ids, UUID ownerId);

    List<Job> findAll(JobStatus statusFilter, String jobTypeFilter);

    default List<Job> findAll(JobStatus statusFilter, String jobTypeFilter, int page, int size) {
        List<Job> all = findAll(statusFilter, jobTypeFilter);
        int fromIndex = Math.min(all.size(), Math.max(0, page) * Math.max(1, size));
        int toIndex = Math.min(all.size(), fromIndex + Math.max(1, size));
        return all.subList(fromIndex, toIndex);
    }

    List<Job> findAllForOwner(JobStatus statusFilter, String jobTypeFilter, UUID ownerId);

    default List<Job> findAllForOwner(JobStatus statusFilter, String jobTypeFilter, UUID ownerId, int page, int size) {
        List<Job> all = findAllForOwner(statusFilter, jobTypeFilter, ownerId);
        int fromIndex = Math.min(all.size(), Math.max(0, page) * Math.max(1, size));
        int toIndex = Math.min(all.size(), fromIndex + Math.max(1, size));
        return all.subList(fromIndex, toIndex);
    }

    void deleteById(JobId id, Instant deletedAt);

    default void deleteById(JobId id) {
        deleteById(id, Instant.now());
    }
}
