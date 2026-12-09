package com.scheduler.api.repository;

import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobId;
import com.scheduler.core.model.JobStatus;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Persistence boundary for jobs, implemented in-memory when persistence is disabled
 * and backed by PostgreSQL / Spring Data JPA in production.
 */
public interface JobRepository {

    Job save(Job job);

    default Job saveAfterTransition(Job job) {
        return save(job);
    }

    Optional<Job> findById(JobId id);

    List<Job> findAll(JobStatus statusFilter, String jobTypeFilter);

    default List<Job> findAll(JobStatus statusFilter, String jobTypeFilter, int page, int size) {
        List<Job> all = findAll(statusFilter, jobTypeFilter);
        int fromIndex = Math.min(all.size(), Math.max(0, page) * Math.max(1, size));
        int toIndex = Math.min(all.size(), fromIndex + Math.max(1, size));
        return all.subList(fromIndex, toIndex);
    }

    void deleteById(JobId id, Instant deletedAt);

    default void deleteById(JobId id) {
        deleteById(id, Instant.now());
    }
}
