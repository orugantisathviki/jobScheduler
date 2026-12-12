package com.scheduler.api.controller;

import com.scheduler.api.dto.CreateJobRequest;
import com.scheduler.api.dto.JobActionRequest;
import com.scheduler.api.dto.JobExecutionAttemptResponse;
import com.scheduler.api.dto.JobResponse;
import com.scheduler.api.dto.JobSummaryResponse;
import com.scheduler.api.dto.PagedResponse;
import com.scheduler.api.dto.UpdateJobRequest;
import com.scheduler.api.service.JobSchedulerService;
import com.scheduler.core.model.JobStatus;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.net.URI;
import java.util.List;
import java.util.UUID;

/**
 * REST controller for job CRUD, manual retry, cancellation, and execution history.
 */
@RestController
@RequestMapping("/api/jobs")
public class JobController {

    private final JobSchedulerService jobSchedulerService;

    public JobController(JobSchedulerService jobSchedulerService) {
        this.jobSchedulerService = jobSchedulerService;
    }

    @PostMapping
    public ResponseEntity<JobResponse> createJob(@Valid @RequestBody CreateJobRequest request) {
        JobResponse created = jobSchedulerService.createJob(request);
        URI location = ServletUriComponentsBuilder.fromCurrentRequest()
                .path("/{id}")
                .buildAndExpand(created.id())
                .toUri();
        return ResponseEntity.created(location).body(created);
    }

    @GetMapping
    public ResponseEntity<List<JobResponse>> listJobs(
            @RequestParam(value = "status", required = false) JobStatus status,
            @RequestParam(value = "jobType", required = false) String jobType,
            @RequestParam(value = "page", required = false) Integer page,
            @RequestParam(value = "size", required = false) Integer size
    ) {
        return ResponseEntity.ok(jobSchedulerService.listJobs(status, jobType, page, size));
    }

    @GetMapping("/paged")
    public ResponseEntity<PagedResponse<JobResponse>> listJobsPaged(
            @RequestParam(value = "status", required = false) JobStatus status,
            @RequestParam(value = "jobType", required = false) String jobType,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "10") int size
    ) {
        return ResponseEntity.ok(jobSchedulerService.listJobsPaged(status, jobType, page, size));
    }

    @GetMapping("/summary")
    public ResponseEntity<JobSummaryResponse> getJobSummary() {
        return ResponseEntity.ok(jobSchedulerService.getJobSummary());
    }

    @GetMapping("/{id}")
    public ResponseEntity<JobResponse> getJob(@PathVariable("id") UUID id) {
        return ResponseEntity.ok(jobSchedulerService.getJob(id));
    }

    @PutMapping("/{id}")
    public ResponseEntity<JobResponse> updateJob(
            @PathVariable("id") UUID id,
            @Valid @RequestBody UpdateJobRequest request
    ) {
        return ResponseEntity.ok(jobSchedulerService.updateJob(id, request));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteJob(@PathVariable("id") UUID id) {
        jobSchedulerService.deleteJob(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/retry")
    public ResponseEntity<JobResponse> retryJob(
            @PathVariable("id") UUID id,
            @Valid @RequestBody(required = false) JobActionRequest request
    ) {
        String reason = request != null ? request.reason() : "Manual API retry";
        return ResponseEntity.ok(jobSchedulerService.retryJob(id, reason));
    }

    @PostMapping("/{id}/cancel")
    public ResponseEntity<JobResponse> cancelJob(
            @PathVariable("id") UUID id,
            @Valid @RequestBody(required = false) JobActionRequest request
    ) {
        String reason = request != null ? request.reason() : "Cancelled via API";
        return ResponseEntity.ok(jobSchedulerService.cancelJob(id, reason));
    }

    @GetMapping("/{id}/executions")
    public ResponseEntity<List<JobExecutionAttemptResponse>> getJobExecutions(@PathVariable("id") UUID id) {
        return ResponseEntity.ok(jobSchedulerService.getJobExecutions(id));
    }
}
