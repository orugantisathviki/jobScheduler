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

    record JobStatusSummary(
            long totalJobs,
            long created,
            long waiting,
            long ready,
            long running,
            long completed,
            long failed,
            long cancelled
    ) {
        public static JobStatusSummary empty() {
            return new JobStatusSummary(0, 0, 0, 0, 0, 0, 0, 0);
        }
    }

    record PagedJobs(
            List<Job> content,
            int page,
            int size,
            long totalElements,
            int totalPages,
            boolean first,
            boolean last
    ) {
    }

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
        return findAllPagedForOwner(statusFilter, jobTypeFilter, ownerId, page, size).content();
    }

    default PagedJobs findAllPaged(JobStatus statusFilter, String jobTypeFilter, int page, int size) {
        List<Job> all = findAll(statusFilter, jobTypeFilter);
        return sliceList(all, page, size);
    }

    default PagedJobs findAllPagedForOwner(
            JobStatus statusFilter,
            String jobTypeFilter,
            UUID ownerId,
            int page,
            int size
    ) {
        List<Job> all = findAllForOwner(statusFilter, jobTypeFilter, ownerId);
        return sliceList(all, page, size);
    }

    JobStatusSummary summarizeByStatus();

    JobStatusSummary summarizeByStatusForOwner(UUID ownerId);

    static PagedJobs sliceList(List<Job> all, int page, int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.max(1, size);
        long totalElements = all.size();
        int totalPages = totalElements == 0 ? 0 : (int) Math.ceil((double) totalElements / safeSize);
        int fromIndex = Math.min(all.size(), safePage * safeSize);
        int toIndex = Math.min(all.size(), fromIndex + safeSize);
        List<Job> slice = all.subList(fromIndex, toIndex);
        boolean first = safePage == 0;
        boolean last = totalPages == 0 || safePage >= totalPages - 1;
        return new PagedJobs(slice, safePage, safeSize, totalElements, totalPages, first, last);
    }

    void deleteById(JobId id, Instant deletedAt);

    default void deleteById(JobId id) {
        deleteById(id, Instant.now());
    }
}
