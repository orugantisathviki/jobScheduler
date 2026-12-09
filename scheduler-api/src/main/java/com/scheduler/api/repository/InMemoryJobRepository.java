package com.scheduler.api.repository;

import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobId;
import com.scheduler.core.model.JobStatus;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Thread-safe in-memory {@link JobRepository} used when {@code scheduler.persistence.enabled=false}.
 */
@Repository
@ConditionalOnProperty(name = "scheduler.persistence.enabled", havingValue = "false")
public class InMemoryJobRepository implements JobRepository {

    private final ConcurrentMap<JobId, Job> store = new ConcurrentHashMap<>();

    @Override
    public Job save(Job job) {
        store.put(job.getId(), job);
        return job;
    }

    @Override
    public Optional<Job> findById(JobId id) {
        return Optional.ofNullable(store.get(id));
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
    public void deleteById(JobId id, Instant deletedAt) {
        store.remove(id);
    }
}
