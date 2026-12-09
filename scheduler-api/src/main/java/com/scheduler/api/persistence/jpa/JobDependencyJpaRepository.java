package com.scheduler.api.persistence.jpa;

import com.scheduler.api.persistence.entity.JobDependencyEntity;
import com.scheduler.api.persistence.entity.JobDependencyId;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Spring Data JPA repository for {@link JobDependencyEntity}.
 */
public interface JobDependencyJpaRepository extends JpaRepository<JobDependencyEntity, JobDependencyId> {

    List<JobDependencyEntity> findByIdJobId(UUID jobId);

    List<JobDependencyEntity> findByIdJobIdIn(Collection<UUID> jobIds);

    @Query("""
            SELECT COUNT(d) > 0
            FROM JobDependencyEntity d
            JOIN JobEntity dependent ON dependent.id = d.id.jobId
            WHERE d.id.prerequisiteId = :prerequisiteId
              AND dependent.deletedAt IS NULL
              AND dependent.status NOT IN (com.scheduler.core.model.JobStatus.COMPLETED, com.scheduler.core.model.JobStatus.CANCELLED)
            """)
    boolean existsActiveNonTerminalDependent(@Param("prerequisiteId") UUID prerequisiteId);
}
