package com.scheduler.core.model;

import com.scheduler.core.exception.InvalidJobConfigurationException;
import com.scheduler.core.exception.InvalidStateTransitionException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JobTest {

    private static final Instant T0 = Instant.parse("2026-01-01T10:00:00Z");

    @Test
    void builderShouldPopulateSensibleDefaults() {
        Job job = Job.builder("daily-report", "REPORT_GEN")
                .submittedAt(T0)
                .build();

        assertThat(job.getId()).isNotNull();
        assertThat(job.getStatus()).isEqualTo(JobStatus.CREATED);
        assertThat(job.getPriority()).isEqualTo(Job.DEFAULT_PRIORITY);
        assertThat(job.getEstimatedDuration()).isEqualTo(Duration.ZERO);
        assertThat(job.getScheduledAt()).isEqualTo(T0);
        assertThat(job.getTimeout()).isEqualTo(Job.DEFAULT_TIMEOUT);
        assertThat(job.getMaxRetries()).isZero();
        assertThat(job.getRetryCount()).isZero();
        assertThat(job.getDependencyIds()).isEmpty();
        assertThat(job.getTransitions()).isEmpty();
    }

    @Test
    void builderShouldRejectInvalidConfigurations() {
        assertThatThrownBy(() -> Job.builder("   ", "TYPE").build())
                .isInstanceOf(InvalidJobConfigurationException.class);

        assertThatThrownBy(() -> Job.builder("job", "").build())
                .isInstanceOf(InvalidJobConfigurationException.class);

        assertThatThrownBy(() -> Job.builder("job", "TYPE").priority(0).build())
                .isInstanceOf(InvalidJobConfigurationException.class);

        assertThatThrownBy(() -> Job.builder("job", "TYPE").priority(11).build())
                .isInstanceOf(InvalidJobConfigurationException.class);

        assertThatThrownBy(() -> Job.builder("job", "TYPE").estimatedDuration(Duration.ofSeconds(-1)).build())
                .isInstanceOf(InvalidJobConfigurationException.class);

        assertThatThrownBy(() -> Job.builder("job", "TYPE").maxRetries(-1).build())
                .isInstanceOf(InvalidJobConfigurationException.class);

        assertThatThrownBy(() -> Job.builder("job", "TYPE").timeout(Duration.ZERO).build())
                .isInstanceOf(InvalidJobConfigurationException.class);

        assertThatThrownBy(() -> Job.builder("job", "TYPE")
                .scheduledAt(T0.plusSeconds(60))
                .deadline(T0.plusSeconds(30))
                .build())
                .isInstanceOf(InvalidJobConfigurationException.class);

        JobId selfId = JobId.generate();
        assertThatThrownBy(() -> Job.builder("job", "TYPE")
                .id(selfId)
                .addDependency(selfId)
                .build())
                .isInstanceOf(InvalidJobConfigurationException.class);
    }

    @Test
    void shouldFollowHappyPathLifecycleAndRecordTransitions() {
        Job job = Job.builder("etl-sync", "ETL")
                .submittedAt(T0)
                .scheduledAt(T0.plusSeconds(10))
                .priority(8)
                .build();

        job.submitToWait(T0.plusSeconds(1), "Admitted to waiting pool");
        assertThat(job.getStatus()).isEqualTo(JobStatus.WAITING);

        assertThat(job.promoteToReady(T0.plusSeconds(10), true, "Schedule arrived")).isTrue();
        assertThat(job.getStatus()).isEqualTo(JobStatus.READY);

        job.start(T0.plusSeconds(12));
        assertThat(job.getStatus()).isEqualTo(JobStatus.RUNNING);
        assertThat(job.getStartedAt()).contains(T0.plusSeconds(12));

        job.complete(T0.plusSeconds(20));
        assertThat(job.getStatus()).isEqualTo(JobStatus.COMPLETED);
        assertThat(job.getCompletedAt()).contains(T0.plusSeconds(20));

        assertThat(job.getTransitions())
                .extracting(JobTransition::toStatus)
                .containsExactly(JobStatus.WAITING, JobStatus.READY, JobStatus.RUNNING, JobStatus.COMPLETED);
    }

    @Test
    void promoteToReadyShouldEnforceTimeDependenciesAndNotCancelled() {
        JobId depId = JobId.generate();
        Job job = Job.builder("dependent-job", "NOTIFY")
                .submittedAt(T0)
                .scheduledAt(T0.plusSeconds(30))
                .addDependency(depId)
                .build();

        job.submitToWait(T0, "Waiting on time and dependency");

        // Before scheduledAt, even if deps completed -> false
        assertThat(job.promoteToReady(T0.plusSeconds(29), true, "Too early")).isFalse();
        assertThat(job.getStatus()).isEqualTo(JobStatus.WAITING);

        // Scheduled time arrived, but dependencies incomplete -> false
        assertThat(job.promoteToReady(T0.plusSeconds(30), false, "Deps pending")).isFalse();
        assertThat(job.getStatus()).isEqualTo(JobStatus.WAITING);

        // Cancelled job must never become READY even when time & deps are satisfied
        job.cancel(T0.plusSeconds(31), "User cancelled");
        assertThat(job.promoteToReady(T0.plusSeconds(35), true, "Should not promote")).isFalse();
        assertThat(job.getStatus()).isEqualTo(JobStatus.CANCELLED);
    }

    @Test
    void shouldSupportAutomaticAndManualRetries() {
        Job job = Job.builder("webhook-dispatch", "WEBHOOK")
                .submittedAt(T0)
                .maxRetries(1)
                .build();

        assertThat(job.promoteToReady(T0, true, "Immediate")).isTrue();
        job.start(T0.plusSeconds(1));

        assertThat(job.canAutoRetry()).isTrue();
        job.scheduleAutomaticRetry(T0.plusSeconds(15), T0.plusSeconds(2), "503 Service Unavailable");

        assertThat(job.getStatus()).isEqualTo(JobStatus.WAITING);
        assertThat(job.getRetryCount()).isEqualTo(1);
        assertThat(job.getScheduledAt()).isEqualTo(T0.plusSeconds(15));
        assertThat(job.getLastError()).contains("503 Service Unavailable");
        assertThat(job.canAutoRetry()).isFalse();

        // Second attempt runs and exhausts automatic retries
        assertThat(job.promoteToReady(T0.plusSeconds(15), true, "Backoff elapsed")).isTrue();
        job.start(T0.plusSeconds(16));

        assertThatThrownBy(() -> job.scheduleAutomaticRetry(T0.plusSeconds(30), T0.plusSeconds(17), "503 again"))
                .isInstanceOf(InvalidJobConfigurationException.class);

        job.fail(T0.plusSeconds(17), "Exhausted retries");
        assertThat(job.getStatus()).isEqualTo(JobStatus.FAILED);

        // Operator manually retries failed job
        job.manualRetry(T0.plusSeconds(60), true, "Operator triggered retry");
        assertThat(job.getStatus()).isEqualTo(JobStatus.READY);
        assertThat(job.getRetryCount()).isEqualTo(2);
        assertThat(job.getCompletedAt()).isEmpty();
    }

    @Test
    void completedJobShouldRejectReExecutionAndCancellation() {
        Job job = Job.builder("one-shot", "TASK").submittedAt(T0).build();
        job.promoteToReady(T0, true, "Ready");
        job.start(T0.plusSeconds(1));
        job.complete(T0.plusSeconds(2));

        assertThat(job.tryStart(T0.plusSeconds(3))).isFalse();
        assertThat(job.tryCancel(T0.plusSeconds(3), "Too late")).isFalse();
        assertThatThrownBy(() -> job.cancel(T0.plusSeconds(3), "Too late"))
                .isInstanceOf(InvalidStateTransitionException.class);
    }

    @Test
    void concurrentTryStartShouldAllowOnlyOneWorkerToClaimReadyJob() throws Exception {
        Job job = Job.builder("contended-job", "COMPUTE").submittedAt(T0).build();
        job.promoteToReady(T0, true, "Ready");

        int workerCount = 16;
        CountDownLatch startGate = new CountDownLatch(1);
        AtomicInteger winners = new AtomicInteger();

        try (ExecutorService pool = Executors.newFixedThreadPool(workerCount)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < workerCount; i++) {
                futures.add(pool.submit(() -> {
                    startGate.await();
                    if (job.tryStart(T0.plusSeconds(1))) {
                        winners.incrementAndGet();
                    }
                    return null;
                }));
            }
            startGate.countDown();
            for (Future<?> future : futures) {
                future.get();
            }
        }

        assertThat(winners.get()).isEqualTo(1);
        Job.JobSnapshot snapshot = job.snapshot();
        assertThat(snapshot.status()).isEqualTo(JobStatus.RUNNING);
        assertThat(snapshot.transitions()).hasSize(2);
    }
}
