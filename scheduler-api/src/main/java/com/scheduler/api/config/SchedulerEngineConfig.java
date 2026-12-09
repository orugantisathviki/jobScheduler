package com.scheduler.api.config;

import com.scheduler.core.dependency.DependencyManager;
import com.scheduler.core.execution.JobExecutionEngine;
import com.scheduler.core.execution.JobHandlerRegistry;
import com.scheduler.core.execution.JobPersistencePort;
import com.scheduler.core.execution.ScheduledExecutorTimeoutScheduler;
import com.scheduler.core.execution.TimeoutScheduler;
import com.scheduler.core.policy.FcfsSchedulingPolicy;
import com.scheduler.core.policy.HybridSchedulingPolicy;
import com.scheduler.core.policy.PrioritySchedulingPolicy;
import com.scheduler.core.policy.SchedulingPolicy;
import com.scheduler.core.policy.SchedulingPolicyType;
import com.scheduler.core.policy.SjfSchedulingPolicy;
import com.scheduler.core.retry.DefaultFailureClassifier;
import com.scheduler.core.retry.ExponentialBackoffRetryPolicy;
import com.scheduler.core.retry.FailureClassifier;
import com.scheduler.core.retry.RetryPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.Duration;

/**
 * Wires pure {@code scheduler-core} engine components into the Spring application context.
 */
@Configuration
@EnableConfigurationProperties(SchedulerProperties.class)
public class SchedulerEngineConfig {

    private static final Logger log = LoggerFactory.getLogger(SchedulerEngineConfig.class);

    @Bean
    public Clock schedulerClock() {
        return Clock.systemUTC();
    }

    @Bean
    public JobHandlerRegistry jobHandlerRegistry() {
        JobHandlerRegistry registry = new JobHandlerRegistry();
        registry.register("NOOP", ctx -> {
        });
        registry.register("ECHO", ctx ->
                log.info("Executed ECHO job {} (attempt={}): {}", ctx.jobId(), ctx.attemptNumber(), ctx.payload()));
        registry.register("SLEEP", ctx -> {
            long sleepMs = 100L;
            if (!ctx.payload().isBlank()) {
                sleepMs = Math.max(0L, Long.parseLong(ctx.payload().trim()));
            }
            Thread.sleep(sleepMs);
        });
        return registry;
    }

    @Bean
    public RetryPolicy retryPolicy(SchedulerProperties properties) {
        SchedulerProperties.RetryProperties retry = properties.getRetry();
        return ExponentialBackoffRetryPolicy.builder()
                .initialDelay(Duration.ofMillis(retry.getInitialDelayMs()))
                .maxDelay(Duration.ofMillis(retry.getMaxDelayMs()))
                .multiplier(retry.getMultiplier())
                .jitterFactor(retry.getJitterFactor())
                .build();
    }

    @Bean
    public FailureClassifier failureClassifier() {
        return DefaultFailureClassifier.defaults();
    }

    @Bean(destroyMethod = "close")
    public TimeoutScheduler timeoutScheduler() {
        return new ScheduledExecutorTimeoutScheduler();
    }

    @Bean(destroyMethod = "close")
    public JobExecutionEngine jobExecutionEngine(
            SchedulerProperties properties,
            JobHandlerRegistry handlerRegistry,
            Clock schedulerClock,
            RetryPolicy retryPolicy,
            FailureClassifier failureClassifier,
            TimeoutScheduler timeoutScheduler,
            ObjectProvider<JobPersistencePort> persistencePortProvider
    ) {
        DependencyManager dependencyManager = new DependencyManager(properties.getFailurePolicy());
        SchedulingPolicy initialPolicy = resolvePolicy(properties.getDefaultPolicy());
        JobPersistencePort persistencePort = resolvePersistencePort(properties, persistencePortProvider.getIfAvailable());
        return new JobExecutionEngine(
                dependencyManager,
                initialPolicy,
                properties.getWorkerCount(),
                handlerRegistry,
                schedulerClock,
                Duration.ofMillis(properties.getSchedulePollIntervalMs()),
                retryPolicy,
                failureClassifier,
                timeoutScheduler,
                persistencePort
        );
    }

    public static JobPersistencePort resolvePersistencePort(
            SchedulerProperties properties,
            JobPersistencePort candidate
    ) {
        if (properties.getPersistence().isEnabled()) {
            if (candidate == null || candidate == JobPersistencePort.NO_OP) {
                throw new IllegalStateException(
                        "scheduler.persistence.enabled=true requires a durable JobPersistencePort implementation; refusing NO_OP fallback");
            }
            return candidate;
        }
        return candidate != null ? candidate : JobPersistencePort.NO_OP;
    }

    public static SchedulingPolicy resolvePolicy(SchedulingPolicyType type) {
        return switch (type) {
            case FCFS -> new FcfsSchedulingPolicy();
            case SJF -> new SjfSchedulingPolicy();
            case PRIORITY -> new PrioritySchedulingPolicy();
            case HYBRID -> new HybridSchedulingPolicy();
        };
    }
}
