package com.scheduler.api.persistence.jpa;

import com.scheduler.api.persistence.entity.SchedulerConfigEntity;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Spring Data JPA repository for {@link SchedulerConfigEntity}.
 */
public interface SchedulerConfigJpaRepository extends JpaRepository<SchedulerConfigEntity, String> {
}
