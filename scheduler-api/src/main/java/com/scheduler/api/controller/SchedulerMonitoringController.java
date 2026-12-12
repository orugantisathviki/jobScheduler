package com.scheduler.api.controller;

import com.scheduler.api.dto.MonitoringMetricsResponse;
import com.scheduler.api.dto.MonitoringQueueResponse;
import com.scheduler.api.dto.MonitoringSummaryResponse;
import com.scheduler.api.dto.WorkersOverviewResponse;
import com.scheduler.api.service.SchedulerMonitoringService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Operational monitoring endpoints backed by live engine gauges and Micrometer counters/timers.
 */
@RestController
@RequestMapping("/api/scheduler/monitoring")
public class SchedulerMonitoringController {

    private final SchedulerMonitoringService monitoringService;

    public SchedulerMonitoringController(SchedulerMonitoringService monitoringService) {
        this.monitoringService = monitoringService;
    }

    @GetMapping("/summary")
    public ResponseEntity<MonitoringSummaryResponse> getSummary() {
        return ResponseEntity.ok(monitoringService.getSummary());
    }

    @GetMapping("/workers")
    public ResponseEntity<WorkersOverviewResponse> getWorkers() {
        return ResponseEntity.ok(monitoringService.getWorkers());
    }

    @GetMapping("/queue")
    public ResponseEntity<MonitoringQueueResponse> getQueue() {
        return ResponseEntity.ok(monitoringService.getQueue());
    }

    @GetMapping("/metrics")
    public ResponseEntity<MonitoringMetricsResponse> getMetrics() {
        return ResponseEntity.ok(monitoringService.getMetrics());
    }
}
