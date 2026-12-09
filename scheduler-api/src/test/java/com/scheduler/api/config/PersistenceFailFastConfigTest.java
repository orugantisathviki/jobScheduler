package com.scheduler.api.config;

import com.scheduler.api.persistence.JobEntityMapper;
import com.scheduler.api.persistence.StartupRecoveryService;
import com.scheduler.api.persistence.entity.JobEntity;
import com.scheduler.api.persistence.entity.JobExecutionAttemptEntity;
import com.scheduler.api.persistence.entity.JobTransitionEntity;
import com.scheduler.api.persistence.jpa.JobDependencyJpaRepository;
import com.scheduler.api.persistence.jpa.JobExecutionAttemptJpaRepository;
import com.scheduler.api.persistence.jpa.JobJpaRepository;
import com.scheduler.api.persistence.jpa.JobTransitionJpaRepository;
import com.scheduler.api.persistence.jpa.SchedulerConfigJpaRepository;
import com.scheduler.core.dependency.DependencyManager;
import com.scheduler.core.execution.JobExecutionEngine;
import com.scheduler.core.execution.JobHandlerRegistry;
import com.scheduler.core.execution.JobPersistencePort;
import com.scheduler.core.execution.ScheduledExecutorTimeoutScheduler;
import com.scheduler.core.model.JobStatus;
import com.scheduler.core.model.RetryDecision;
import com.scheduler.core.policy.FcfsSchedulingPolicy;
import com.scheduler.core.retry.DefaultFailureClassifier;
import com.scheduler.core.retry.ExponentialBackoffRetryPolicy;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PersistenceFailFastConfigTest {

    @Test
    void persistenceEnabledModeCannotSilentlyFallBackToNoOp() {
        SchedulerProperties enabledProps = new SchedulerProperties();
        enabledProps.getPersistence().setEnabled(true);

        assertThatThrownBy(() -> SchedulerEngineConfig.resolvePersistencePort(enabledProps, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("refusing NO_OP fallback");

        assertThatThrownBy(() -> SchedulerEngineConfig.resolvePersistencePort(enabledProps, JobPersistencePort.NO_OP))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("refusing NO_OP fallback");

        SchedulerProperties disabledProps = new SchedulerProperties();
        disabledProps.getPersistence().setEnabled(false);
        assertThat(SchedulerEngineConfig.resolvePersistencePort(disabledProps, null))
                .isSameAs(JobPersistencePort.NO_OP);
    }

    @Test
    void lifecycleCoordinatorMustFailFastIfPersistenceEnabledWithoutRecoveryService() {
        SchedulerProperties props = new SchedulerProperties();
        props.getPersistence().setEnabled(true);

        DefaultListableBeanFactory beanFactory = new DefaultListableBeanFactory();
        ObjectProvider<StartupRecoveryService> emptyProvider = beanFactory.getBeanProvider(StartupRecoveryService.class);

        try (ScheduledExecutorTimeoutScheduler timeoutScheduler = new ScheduledExecutorTimeoutScheduler();
             JobExecutionEngine engine = new JobExecutionEngine(
                     new DependencyManager(),
                     new FcfsSchedulingPolicy(),
                     1,
                     new JobHandlerRegistry(),
                     Clock.systemUTC(),
                     Duration.ofMillis(20),
                     ExponentialBackoffRetryPolicy.defaults(),
                     DefaultFailureClassifier.defaults(),
                     timeoutScheduler
             )) {
            SchedulerLifecycleCoordinator coordinator = new SchedulerLifecycleCoordinator(engine, props, emptyProvider);

            assertThatThrownBy(coordinator::start)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("StartupRecoveryService");

            assertThat(engine.isRunning()).isFalse();
        }
    }

    @Test
    void startupRecoveryClosesExistingUnfinishedAttemptInsteadOfInsertingDuplicate() {
        Instant t0 = Instant.parse("2026-01-01T10:00:00Z");
        UUID jobId = UUID.randomUUID();

        JobEntity runningJob = new JobEntity();
        runningJob.setId(jobId);
        runningJob.setName("interrupted-job");
        runningJob.setJobType("NOOP");
        runningJob.setPayload("");
        runningJob.setStatus(JobStatus.RUNNING);
        runningJob.setPriority(5);
        runningJob.setEstimatedDurationMs(10);
        runningJob.setSubmittedAt(t0);
        runningJob.setScheduledAt(t0);
        runningJob.setStartedAt(t0.plusSeconds(1));
        runningJob.setRetryCount(0);
        runningJob.setMaxRetries(1);
        runningJob.setTimeoutMs(5000);
        runningJob.setExecutionSequence(1L);
        runningJob.setExecutionOwner("old-instance");
        runningJob.setWorkerId("worker-1");
        runningJob.setLeaseUntil(t0.plusSeconds(6));

        JobExecutionAttemptEntity unfinishedAttempt = new JobExecutionAttemptEntity();
        unfinishedAttempt.setId(UUID.randomUUID());
        unfinishedAttempt.setJobId(jobId);
        unfinishedAttempt.setAttemptNumber(1);
        unfinishedAttempt.setRetry(false);
        unfinishedAttempt.setWorkerId("worker-1");
        unfinishedAttempt.setStartedAt(t0.plusSeconds(1));
        unfinishedAttempt.setFinishedAt(null);
        unfinishedAttempt.setOutcomeStatus("RUNNING");
        unfinishedAttempt.setTimedOut(false);
        unfinishedAttempt.setRetryDecision(RetryDecision.NOT_APPLICABLE);

        List<JobExecutionAttemptEntity> savedAttempts = new ArrayList<>();
        List<JobTransitionEntity> savedTransitions = new ArrayList<>();

        JobJpaRepository jobRepo = proxy(JobJpaRepository.class, (method, args) -> switch (method) {
            case "findAllByDeletedAtIsNullOrderBySubmittedAtDescIdAsc" -> List.of(runningJob);
            case "saveAndFlush" -> args[0];
            default -> throw new UnsupportedOperationException(method);
        });
        JobDependencyJpaRepository depRepo = proxy(JobDependencyJpaRepository.class, (method, args) -> switch (method) {
            case "findByIdJobIdIn" -> List.of();
            default -> throw new UnsupportedOperationException(method);
        });
        JobExecutionAttemptJpaRepository attemptRepo = proxy(
                JobExecutionAttemptJpaRepository.class, (method, args) -> switch (method) {
                    case "findByJobIdInOrderByAttemptNumberAsc" -> List.of(unfinishedAttempt);
                    case "saveAndFlush" -> {
                        JobExecutionAttemptEntity entity = (JobExecutionAttemptEntity) args[0];
                        savedAttempts.add(entity);
                        yield entity;
                    }
                    default -> throw new UnsupportedOperationException(method);
                });
        JobTransitionJpaRepository transitionRepo = proxy(
                JobTransitionJpaRepository.class, (method, args) -> switch (method) {
                    case "findByJobIdInOrderByOccurredAtAscIdAsc" -> List.of();
                    case "saveAndFlush" -> {
                        JobTransitionEntity entity = (JobTransitionEntity) args[0];
                        savedTransitions.add(entity);
                        yield entity;
                    }
                    default -> throw new UnsupportedOperationException(method);
                });
        SchedulerConfigJpaRepository configRepo = proxy(
                SchedulerConfigJpaRepository.class, (method, args) -> switch (method) {
                    case "findById" -> Optional.empty();
                    default -> throw new UnsupportedOperationException(method);
                });

        Clock fixedClock = Clock.fixed(t0.plusSeconds(10), ZoneOffset.UTC);
        try (ScheduledExecutorTimeoutScheduler timeoutScheduler = new ScheduledExecutorTimeoutScheduler();
             JobExecutionEngine engine = new JobExecutionEngine(
                     new DependencyManager(),
                     new FcfsSchedulingPolicy(),
                     1,
                     new JobHandlerRegistry(),
                     fixedClock,
                     Duration.ofMillis(20),
                     ExponentialBackoffRetryPolicy.defaults(),
                     DefaultFailureClassifier.defaults(),
                     timeoutScheduler
             )) {
            StartupRecoveryService service = new StartupRecoveryService(
                    jobRepo, depRepo, attemptRepo, transitionRepo, configRepo,
                    new JobEntityMapper(),
                    engine,
                    ExponentialBackoffRetryPolicy.defaults(),
                    fixedClock
            );

            StartupRecoveryService.RecoveryReport report = service.recover();

            assertThat(report.recoveredRunning()).isEqualTo(1);
            assertThat(report.requeuedRunning()).isEqualTo(1);
            assertThat(unfinishedAttempt.getOutcomeStatus()).isEqualTo("INTERRUPTED");
            assertThat(unfinishedAttempt.getFinishedAt()).isEqualTo(t0.plusSeconds(10));
            assertThat(unfinishedAttempt.getFailureReason())
                    .isEqualTo(StartupRecoveryService.CRASH_INTERRUPTION_REASON);
            assertThat(unfinishedAttempt.getRetryDecision()).isEqualTo(RetryDecision.SCHEDULED_RETRY);
            assertThat(runningJob.getExecutionOwner()).isNull();
            assertThat(runningJob.getWorkerId()).isNull();
            assertThat(runningJob.getLeaseUntil()).isNull();

            // Updated existing attempt row once; never inserted a duplicate attempt
            assertThat(savedAttempts).containsExactly(unfinishedAttempt);
            assertThat(savedTransitions).hasSize(1);
        }
    }

    @FunctionalInterface
    private interface StubInvocation {
        Object invoke(String methodName, Object[] args);
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> iface, StubInvocation handler) {
        return (T) Proxy.newProxyInstance(
                iface.getClassLoader(),
                new Class<?>[]{iface},
                (p, method, args) -> handler.invoke(method.getName(), args)
        );
    }
}
