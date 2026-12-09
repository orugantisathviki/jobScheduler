package com.scheduler.api.controller;

import com.scheduler.api.dto.QueueSnapshotResponse;
import com.scheduler.api.dto.SchedulerMetricsResponse;
import com.scheduler.api.dto.SwitchPolicyRequest;
import com.scheduler.api.dto.WorkersOverviewResponse;
import com.scheduler.api.service.JobSchedulerService;
import com.scheduler.core.policy.SchedulingPolicyType;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * REST controller exposing scheduler queue, worker pool, metrics, and runtime policy configuration.
 */
@RestController
@RequestMapping("/api/scheduler")
public class SchedulerController {

    private final JobSchedulerService jobSchedulerService;

    public SchedulerController(JobSchedulerService jobSchedulerService) {
        this.jobSchedulerService = jobSchedulerService;
    }

    @GetMapping("/queue")
    public ResponseEntity<QueueSnapshotResponse> getQueue() {
        return ResponseEntity.ok(jobSchedulerService.getQueueSnapshot());
    }

    @GetMapping("/workers")
    public ResponseEntity<WorkersOverviewResponse> getWorkers() {
        return ResponseEntity.ok(jobSchedulerService.getWorkersOverview());
    }

    @GetMapping("/metrics")
    public ResponseEntity<SchedulerMetricsResponse> getMetrics() {
        return ResponseEntity.ok(jobSchedulerService.getMetrics());
    }

    @PutMapping("/policy")
    public ResponseEntity<Map<String, SchedulingPolicyType>> switchPolicy(
            @Valid @RequestBody SwitchPolicyRequest request
    ) {
        SchedulingPolicyType updated = jobSchedulerService.switchPolicy(request);
        return ResponseEntity.ok(Map.of("activePolicy", updated));
    }
}
