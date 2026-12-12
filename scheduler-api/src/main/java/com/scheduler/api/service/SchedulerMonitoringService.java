package com.scheduler.api.service;

import com.scheduler.api.dto.JobResponse;
import com.scheduler.api.dto.MonitoringMetricsResponse;
import com.scheduler.api.dto.MonitoringQueueResponse;
import com.scheduler.api.dto.MonitoringSummaryResponse;
import com.scheduler.api.dto.WorkerSnapshotResponse;
import com.scheduler.api.dto.WorkersOverviewResponse;
import com.scheduler.api.monitoring.MicrometerSchedulerMetrics;
import com.scheduler.core.execution.JobExecutionEngine;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.List;
import java.util.Objects;

/**
 * Read-only operational monitoring service backed strictly by live in-memory engine state
 * and Micrometer counters/timers so frequent monitoring polls avoid database queries.
 */
@Service
public class SchedulerMonitoringService {

    private final JobExecutionEngine engine;
    private final MicrometerSchedulerMetrics metrics;
    private final Clock clock;

    public SchedulerMonitoringService(
            JobExecutionEngine engine,
            MicrometerSchedulerMetrics metrics,
            Clock clock
    ) {
        this.engine = Objects.requireNonNull(engine, "engine must not be null");
        this.metrics = Objects.requireNonNull(metrics, "metrics must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public MonitoringSummaryResponse getSummary() {
        MicrometerSchedulerMetrics.CumulativeSnapshot cum = metrics.snapshot();
        int totalWorkers = engine.totalWorkerCount();
        int activeWorkers = Math.max(0, engine.activeWorkerCount());
        int availableWorkers = Math.max(0, engine.availableWorkerCount());
        double utilization = totalWorkers == 0 ? 0.0 : (double) activeWorkers / totalWorkers;

        return new MonitoringSummaryResponse(
                clock.instant(),
                engine.activePolicyType(),
                engine.isRunning(),
                new MonitoringSummaryResponse.CumulativeSummary(
                        cum.submittedJobs(),
                        cum.completedJobs(),
                        cum.failedJobs(),
                        cum.cancelledJobs(),
                        cum.retriedJobs(),
                        cum.timedOutJobs()
                ),
                new MonitoringSummaryResponse.CurrentStateSummary(
                        engine.readyQueueSize(),
                        engine.waitingQueueSize(),
                        activeWorkers,
                        availableWorkers,
                        totalWorkers,
                        utilization
                )
        );
    }

    public WorkersOverviewResponse getWorkers() {
        int total = engine.totalWorkerCount();
        int available = Math.max(0, engine.availableWorkerCount());
        int active = Math.max(0, engine.activeWorkerCount());
        double utilization = total == 0 ? 0.0 : (double) active / total;
        List<WorkerSnapshotResponse> workers = engine.workerSnapshots().stream()
                .map(WorkerSnapshotResponse::from)
                .toList();
        return new WorkersOverviewResponse(total, available, active, utilization, workers);
    }

    public MonitoringQueueResponse getQueue() {
        List<JobResponse> readyJobs = engine.queuedJobsSnapshot().stream()
                .map(JobResponse::from)
                .toList();
        return new MonitoringQueueResponse(
                engine.activePolicyType(),
                readyJobs.size(),
                engine.waitingQueueSize(),
                clock.instant(),
                readyJobs
        );
    }

    public MonitoringMetricsResponse getMetrics() {
        MicrometerSchedulerMetrics.CumulativeSnapshot cum = metrics.snapshot();
        int totalWorkers = engine.totalWorkerCount();
        int activeWorkers = Math.max(0, engine.activeWorkerCount());
        int availableWorkers = Math.max(0, engine.availableWorkerCount());
        double utilization = totalWorkers == 0 ? 0.0 : (double) activeWorkers / totalWorkers;

        return new MonitoringMetricsResponse(
                clock.instant(),
                engine.activePolicyType(),
                new MonitoringMetricsResponse.CumulativeMetrics(
                        cum.submittedJobs(),
                        cum.completedJobs(),
                        cum.failedJobs(),
                        cum.cancelledJobs(),
                        cum.retriedJobs(),
                        cum.timedOutJobs(),
                        cum.executionAttemptsRecorded(),
                        cum.averageExecutionDurationMs(),
                        cum.maxExecutionDurationMs(),
                        cum.queueWaitSamplesRecorded(),
                        cum.averageQueueWaitDurationMs(),
                        cum.maxQueueWaitDurationMs()
                ),
                new MonitoringMetricsResponse.CurrentStateMetrics(
                        engine.readyQueueSize(),
                        engine.waitingQueueSize(),
                        activeWorkers,
                        availableWorkers,
                        totalWorkers,
                        utilization
                )
        );
    }
}
