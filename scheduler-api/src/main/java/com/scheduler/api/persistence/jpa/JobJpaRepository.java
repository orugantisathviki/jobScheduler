package com.scheduler.api.persistence.jpa;

import com.scheduler.api.persistence.entity.JobEntity;
import com.scheduler.core.model.JobStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Spring Data JPA repository for {@link JobEntity}.
 */
public interface JobJpaRepository extends JpaRepository<JobEntity, UUID> {

    Optional<JobEntity> findByIdAndDeletedAtIsNull(UUID id);

    List<JobEntity> findAllByDeletedAtIsNullOrderBySubmittedAtDescIdAsc();

    @Query("""
            SELECT j FROM JobEntity j
            WHERE j.deletedAt IS NULL
              AND (:status IS NULL OR j.status = :status)
              AND (:jobType IS NULL OR LOWER(j.jobType) = LOWER(:jobType))
            """)
    Page<JobEntity> findFiltered(
            @Param("status") JobStatus status,
            @Param("jobType") String jobType,
            Pageable pageable
    );

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE jobs
            SET status = 'RUNNING',
                started_at = :startedAt,
                completed_at = NULL,
                execution_sequence = execution_sequence + 1,
                execution_owner = :owner,
                worker_id = :workerId,
                lease_until = :leaseUntil,
                version = version + 1
            WHERE id = :id
              AND status = 'READY'
              AND deleted_at IS NULL
            """, nativeQuery = true)
    int claimReadyJob(
            @Param("id") UUID id,
            @Param("startedAt") Instant startedAt,
            @Param("owner") String owner,
            @Param("workerId") String workerId,
            @Param("leaseUntil") Instant leaseUntil
    );

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE jobs
            SET status = :status,
                scheduled_at = :scheduledAt,
                completed_at = :completedAt,
                retry_count = :retryCount,
                last_error = :lastError,
                execution_owner = NULL,
                worker_id = NULL,
                lease_until = NULL,
                version = version + 1
            WHERE id = :id
              AND execution_sequence = :expectedSequence
              AND deleted_at IS NULL
            """, nativeQuery = true)
    int updateOutcomeFenced(
            @Param("id") UUID id,
            @Param("expectedSequence") long expectedSequence,
            @Param("status") String status,
            @Param("scheduledAt") Instant scheduledAt,
            @Param("completedAt") Instant completedAt,
            @Param("retryCount") int retryCount,
            @Param("lastError") String lastError
    );

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE jobs
            SET status = :status,
                completed_at = :completedAt,
                last_error = :lastError,
                execution_owner = NULL,
                worker_id = NULL,
                lease_until = NULL,
                version = version + 1
            WHERE id = :id
              AND deleted_at IS NULL
            """, nativeQuery = true)
    int updateStatusDirect(
            @Param("id") UUID id,
            @Param("status") String status,
            @Param("completedAt") Instant completedAt,
            @Param("lastError") String lastError
    );

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE jobs
            SET status = :status,
                completed_at = :completedAt,
                last_error = :lastError,
                execution_owner = NULL,
                worker_id = NULL,
                lease_until = NULL,
                version = version + 1
            WHERE id = :id
              AND status = 'RUNNING'
              AND execution_owner = :owner
              AND deleted_at IS NULL
            """, nativeQuery = true)
    int reconcileAbortedClaim(
            @Param("id") UUID id,
            @Param("owner") String owner,
            @Param("status") String status,
            @Param("completedAt") Instant completedAt,
            @Param("lastError") String lastError
    );

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE jobs
            SET status = 'READY',
                version = version + 1
            WHERE id = :id
              AND status = 'WAITING'
              AND deleted_at IS NULL
            """, nativeQuery = true)
    int promoteWaitingToReady(@Param("id") UUID id);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE jobs
            SET deleted_at = :deletedAt,
                version = version + 1
            WHERE id = :id
              AND status <> 'RUNNING'
              AND deleted_at IS NULL
            """, nativeQuery = true)
    int softDeleteIfNotRunning(@Param("id") UUID id, @Param("deletedAt") Instant deletedAt);
}
