package com.scheduler.api.monitoring;

import com.scheduler.core.execution.JobExecutionResult;
import com.scheduler.core.execution.SchedulerMetricsListener;
import com.scheduler.core.model.Job;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Binds verified {@code scheduler-core} lifecycle events to low-cardinality Micrometer
 * {@link Counter} and {@link Timer} instruments without storing job IDs as tags.
 */
@Component
public class MicrometerSchedulerMetrics implements SchedulerMetricsListener {

    public static final String METRIC_JOBS_SUBMITTED = "scheduler.jobs.submitted";
    public static final String METRIC_JOBS_COMPLETED = "scheduler.jobs.completed";
    public static final String METRIC_JOBS_FAILED = "scheduler.jobs.failed";
    public static final String METRIC_JOBS_CANCELLED = "scheduler.jobs.cancelled";
    public static final String METRIC_JOBS_RETRIED = "scheduler.jobs.retried";
    public static final String METRIC_JOBS_TIMED_OUT = "scheduler.jobs.timed_out";

    public static final String METRIC_QUEUE_READY_SIZE = "scheduler.queue.ready.size";
    public static final String METRIC_QUEUE_WAITING_SIZE = "scheduler.queue.waiting.size";

    public static final String METRIC_WORKERS_ACTIVE = "scheduler.workers.active";
    public static final String METRIC_WORKERS_AVAILABLE = "scheduler.workers.available";
    public static final String METRIC_WORKERS_TOTAL = "scheduler.workers.total";

    public static final String METRIC_EXECUTION_DURATION = "scheduler.job.execution.duration";
    public static final String METRIC_QUEUE_WAIT_DURATION = "scheduler.job.queue.wait.duration";

    private final Counter submittedCounter;
    private final Counter completedCounter;
    private final Counter failedCounter;
    private final Counter cancelledCounter;
    private final Counter retriedCounter;
    private final Counter timedOutCounter;
    private final Timer executionDurationTimer;
    private final Timer queueWaitDurationTimer;

    public MicrometerSchedulerMetrics(MeterRegistry registry) {
        Objects.requireNonNull(registry, "registry must not be null");
        this.submittedCounter = Counter.builder(METRIC_JOBS_SUBMITTED)
                .description("Cumulative count of successfully submitted jobs")
                .register(registry);
        this.completedCounter = Counter.builder(METRIC_JOBS_COMPLETED)
                .description("Cumulative count of completed jobs")
                .register(registry);
        this.failedCounter = Counter.builder(METRIC_JOBS_FAILED)
                .description("Cumulative count of jobs that reached terminal FAILED state")
                .register(registry);
        this.cancelledCounter = Counter.builder(METRIC_JOBS_CANCELLED)
                .description("Cumulative count of cancelled jobs (including dependency cascades)")
                .register(registry);
        this.retriedCounter = Counter.builder(METRIC_JOBS_RETRIED)
                .description("Cumulative count of scheduled automatic or manual retries")
                .register(registry);
        this.timedOutCounter = Counter.builder(METRIC_JOBS_TIMED_OUT)
                .description("Cumulative count of execution attempts that timed out")
                .register(registry);
        this.executionDurationTimer = Timer.builder(METRIC_EXECUTION_DURATION)
                .description("Duration of job execution attempts processed by worker threads")
                .publishPercentileHistogram(false)
                .register(registry);
        this.queueWaitDurationTimer = Timer.builder(METRIC_QUEUE_WAIT_DURATION)
                .description("Elapsed wait duration from job eligibility timestamp to worker claim")
                .publishPercentileHistogram(false)
                .register(registry);
    }

    @Override
    public void onJobSubmitted(Job job) {
        submittedCounter.increment();
    }

    @Override
    public void onExecutionStarted(Job job, int attemptNumber, Duration queueWaitDuration) {
        if (queueWaitDuration != null && !queueWaitDuration.isNegative()) {
            queueWaitDurationTimer.record(queueWaitDuration);
        }
    }

    @Override
    public void onAttemptFinished(JobExecutionResult result, Duration executionDuration) {
        if (executionDuration != null && !executionDuration.isNegative()) {
            executionDurationTimer.record(executionDuration);
        }
    }

    @Override
    public void onJobCompleted(Job job, JobExecutionResult result) {
        completedCounter.increment();
    }

    @Override
    public void onJobFailed(Job job) {
        failedCounter.increment();
    }

    @Override
    public void onJobCancelled(Job job) {
        cancelledCounter.increment();
    }

    @Override
    public void onRetryScheduled(Job job, Instant nextRetryAt) {
        retriedCounter.increment();
    }

    @Override
    public void onJobTimedOut(Job job, int attemptNumber) {
        timedOutCounter.increment();
    }

    public CumulativeSnapshot snapshot() {
        return new CumulativeSnapshot(
                Math.round(submittedCounter.count()),
                Math.round(completedCounter.count()),
                Math.round(failedCounter.count()),
                Math.round(cancelledCounter.count()),
                Math.round(retriedCounter.count()),
                Math.round(timedOutCounter.count()),
                executionDurationTimer.count(),
                executionDurationTimer.count() == 0 ? 0.0 : executionDurationTimer.mean(TimeUnit.MILLISECONDS),
                executionDurationTimer.max(TimeUnit.MILLISECONDS),
                queueWaitDurationTimer.count(),
                queueWaitDurationTimer.count() == 0 ? 0.0 : queueWaitDurationTimer.mean(TimeUnit.MILLISECONDS),
                queueWaitDurationTimer.max(TimeUnit.MILLISECONDS)
        );
    }

    public record CumulativeSnapshot(
            long submittedJobs,
            long completedJobs,
            long failedJobs,
            long cancelledJobs,
            long retriedJobs,
            long timedOutJobs,
            long executionAttemptsRecorded,
            double averageExecutionDurationMs,
            double maxExecutionDurationMs,
            long queueWaitSamplesRecorded,
            double averageQueueWaitDurationMs,
            double maxQueueWaitDurationMs
    ) {
    }
}
