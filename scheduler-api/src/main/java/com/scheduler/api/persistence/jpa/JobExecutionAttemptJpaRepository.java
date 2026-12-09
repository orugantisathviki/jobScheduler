package com.scheduler.api.persistence.jpa;

import com.scheduler.api.persistence.entity.JobExecutionAttemptEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Spring Data JPA repository for {@link JobExecutionAttemptEntity}.
 */
public interface JobExecutionAttemptJpaRepository extends JpaRepository<JobExecutionAttemptEntity, UUID> {

    Optional<JobExecutionAttemptEntity> findByJobIdAndAttemptNumber(UUID jobId, int attemptNumber);

    List<JobExecutionAttemptEntity> findByJobIdOrderByAttemptNumberAsc(UUID jobId);

    List<JobExecutionAttemptEntity> findByJobIdInOrderByAttemptNumberAsc(Collection<UUID> jobIds);

    Optional<JobExecutionAttemptEntity> findFirstByJobIdAndFinishedAtIsNullOrderByAttemptNumberDesc(UUID jobId);
}
