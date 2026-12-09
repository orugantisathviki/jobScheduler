package com.scheduler.api.config;

import com.scheduler.api.persistence.StartupRecoveryService;
import com.scheduler.core.execution.JobExecutionEngine;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Guarantees {@link StartupRecoveryService#recover()} completes before
 * {@link JobExecutionEngine#start()} begins dispatching jobs.
 */
@Component
public class SchedulerLifecycleCoordinator implements SmartLifecycle {

    private final JobExecutionEngine engine;
    private final SchedulerProperties properties;
    private final ObjectProvider<StartupRecoveryService> recoveryServiceProvider;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public SchedulerLifecycleCoordinator(
            JobExecutionEngine engine,
            SchedulerProperties properties,
            ObjectProvider<StartupRecoveryService> recoveryServiceProvider
    ) {
        this.engine = engine;
        this.properties = properties;
        this.recoveryServiceProvider = recoveryServiceProvider;
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        StartupRecoveryService recoveryService = recoveryServiceProvider.getIfAvailable();
        if (properties.getPersistence().isEnabled() && recoveryService == null) {
            running.set(false);
            throw new IllegalStateException(
                    "scheduler.persistence.enabled=true requires StartupRecoveryService before starting dispatcher");
        }
        if (recoveryService != null) {
            recoveryService.recover();
        }
        engine.start();
    }

    @Override
    public void stop() {
        if (running.compareAndSet(true, false)) {
            engine.close();
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 100;
    }
}
