package com.scheduler.api.config;

import com.scheduler.api.monitoring.MicrometerSchedulerMetrics;
import com.scheduler.core.dependency.DependencyManager;
import com.scheduler.core.execution.JobExecutionEngine;
import com.scheduler.core.execution.JobHandlerRegistry;
import com.scheduler.core.execution.JobPersistencePort;
import com.scheduler.core.execution.ScheduledExecutorTimeoutScheduler;
import com.scheduler.core.execution.SchedulerMetricsListener;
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
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.info.InfoContributor;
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
                log.info("Executed ECHO job jobId={} attemptNumber={} payloadLength={}",
                        ctx.jobId(), ctx.attemptNumber(), ctx.payload().length()));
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
            ObjectProvider<JobPersistencePort> persistencePortProvider,
            ObjectProvider<SchedulerMetricsListener> metricsListenerProvider
    ) {
        DependencyManager dependencyManager = new DependencyManager(properties.getFailurePolicy());
        SchedulingPolicy initialPolicy = resolvePolicy(properties.getDefaultPolicy());
        JobPersistencePort persistencePort = resolvePersistencePort(properties, persistencePortProvider.getIfAvailable());
        SchedulerMetricsListener metricsListener = metricsListenerProvider
                .getIfAvailable(() -> SchedulerMetricsListener.NO_OP);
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
                persistencePort,
                metricsListener
        );
    }

    @Bean
    public MeterBinder schedulerStateMeterBinder(JobExecutionEngine engine) {
        return registry -> {
            Gauge.builder(MicrometerSchedulerMetrics.METRIC_QUEUE_READY_SIZE, engine,
                            e -> Math.max(0, e.readyQueueSize()))
                    .description("Current count of READY jobs waiting in the priority queue")
                    .register(registry);
            Gauge.builder(MicrometerSchedulerMetrics.METRIC_QUEUE_WAITING_SIZE, engine,
                            e -> Math.max(0, e.waitingQueueSize()))
                    .description("Current count of WAITING jobs blocked on schedule time, backoff, or dependencies")
                    .register(registry);
            Gauge.builder(MicrometerSchedulerMetrics.METRIC_WORKERS_ACTIVE, engine,
                            e -> Math.max(0, e.activeWorkerCount()))
                    .description("Current number of busy worker threads executing jobs")
                    .register(registry);
            Gauge.builder(MicrometerSchedulerMetrics.METRIC_WORKERS_AVAILABLE, engine,
                            e -> Math.max(0, e.availableWorkerCount()))
                    .description("Current number of idle worker slots available for dispatch")
                    .register(registry);
            Gauge.builder(MicrometerSchedulerMetrics.METRIC_WORKERS_TOTAL, engine,
                            e -> Math.max(0, e.totalWorkerCount()))
                    .description("Configured fixed worker pool capacity")
                    .register(registry);
        };
    }

    @Bean
    public InfoContributor schedulerInfoContributor() {
        return builder -> builder.withDetail("application", java.util.Map.of(
                "name", "job-scheduler-api",
                "description", "Intelligent Job Scheduling and Execution Engine",
                "deploymentScope", "single-instance"
        ));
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
