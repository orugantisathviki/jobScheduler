package com.scheduler.api.monitoring;

import com.scheduler.core.execution.JobExecutionEngine;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * Spring Boot Actuator {@link HealthIndicator} reporting live status of the scheduler
 * dispatch loop and worker pool without exposing sensitive configuration or credentials.
 */
@Component("scheduler")
public class SchedulerHealthIndicator implements HealthIndicator {

    private final JobExecutionEngine engine;

    public SchedulerHealthIndicator(JobExecutionEngine engine) {
        this.engine = engine;
    }

    @Override
    public Health health() {
        int totalWorkers = engine.totalWorkerCount();
        int activeWorkers = Math.max(0, engine.activeWorkerCount());
        int availableWorkers = Math.max(0, engine.availableWorkerCount());
        boolean running = engine.isRunning();

        Health.Builder builder = (running && totalWorkers > 0)
                ? Health.up()
                : Health.down();

        return builder
                .withDetail("engineRunning", running)
                .withDetail("activePolicy", engine.activePolicyType().name())
                .withDetail("totalWorkers", totalWorkers)
                .withDetail("activeWorkers", activeWorkers)
                .withDetail("availableWorkers", availableWorkers)
                .withDetail("readyQueueSize", engine.readyQueueSize())
                .withDetail("waitingQueueSize", engine.waitingQueueSize())
                .build();
    }
}
