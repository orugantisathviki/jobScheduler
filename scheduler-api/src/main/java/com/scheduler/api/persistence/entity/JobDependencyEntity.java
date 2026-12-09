package com.scheduler.api.persistence.entity;

import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

/**
 * JPA entity mapped to {@code job_dependencies}.
 */
@Entity
@Table(name = "job_dependencies")
public class JobDependencyEntity {

    @EmbeddedId
    private JobDependencyId id;

    public JobDependencyEntity() {
    }

    public JobDependencyEntity(JobDependencyId id) {
        this.id = id;
    }

    public JobDependencyId getId() {
        return id;
    }

    public void setId(JobDependencyId id) {
        this.id = id;
    }
}
