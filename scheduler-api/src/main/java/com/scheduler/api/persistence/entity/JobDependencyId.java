package com.scheduler.api.persistence.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;

import java.io.Serializable;
import java.util.Objects;
import java.util.UUID;

/**
 * Composite primary key for {@link JobDependencyEntity}.
 */
@Embeddable
public class JobDependencyId implements Serializable {

    @Column(name = "job_id", nullable = false)
    private UUID jobId;

    @Column(name = "prerequisite_id", nullable = false)
    private UUID prerequisiteId;

    public JobDependencyId() {
    }

    public JobDependencyId(UUID jobId, UUID prerequisiteId) {
        this.jobId = jobId;
        this.prerequisiteId = prerequisiteId;
    }

    public UUID getJobId() {
        return jobId;
    }

    public UUID getPrerequisiteId() {
        return prerequisiteId;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof JobDependencyId that)) return false;
        return Objects.equals(jobId, that.jobId) && Objects.equals(prerequisiteId, that.prerequisiteId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(jobId, prerequisiteId);
    }
}
