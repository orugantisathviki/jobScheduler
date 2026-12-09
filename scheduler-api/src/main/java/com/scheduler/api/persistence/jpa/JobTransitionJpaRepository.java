package com.scheduler.api.persistence.jpa;

import com.scheduler.api.persistence.entity.JobTransitionEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Spring Data JPA repository for {@link JobTransitionEntity}.
 */
public interface JobTransitionJpaRepository extends JpaRepository<JobTransitionEntity, Long> {

    List<JobTransitionEntity> findByJobIdOrderByOccurredAtAscIdAsc(UUID jobId);

    List<JobTransitionEntity> findByJobIdInOrderByOccurredAtAscIdAsc(Collection<UUID> jobIds);
}
