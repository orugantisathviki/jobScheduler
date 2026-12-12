package com.scheduler.api.monitoring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scheduler.api.security.AuthenticatedUser;
import com.scheduler.api.security.JwtService;
import com.scheduler.api.security.UserRole;
import com.scheduler.core.execution.JobHandlerRegistry;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureObservability
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class SchedulerMonitoringIntegrationTest {

    @TestConfiguration
    static class MonitoringTestHandlerConfig {
        @Bean
        CountDownLatch barrierEntered() {
            return new CountDownLatch(1);
        }

        @Bean
        CountDownLatch barrierRelease() {
            return new CountDownLatch(1);
        }

        @Bean
        AtomicInteger retryCounter() {
            return new AtomicInteger(0);
        }

        @Bean
        String registerMonitoringTestHandlers(
                JobHandlerRegistry registry,
                CountDownLatch barrierEntered,
                CountDownLatch barrierRelease,
                AtomicInteger retryCounter
        ) {
            registry.register("BLOCKING_WORK", ctx -> {
                barrierEntered.countDown();
                barrierRelease.await(3, TimeUnit.SECONDS);
            });
            registry.register("FAIL_ONCE", ctx -> {
                if (retryCounter.incrementAndGet() == 1) {
                    throw new IllegalStateException("Transient failure for monitoring test");
                }
            });
            registry.register("SLOW_TIMEOUT", ctx -> {
                try {
                    Thread.sleep(3_000);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            });
            registry.register("ALWAYS_FAIL", ctx -> {
                throw new IllegalArgumentException("Non-retryable exception");
            });
            return "registered";
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private CountDownLatch barrierEntered;

    @Autowired
    private CountDownLatch barrierRelease;

    @Autowired
    private JwtService jwtService;

    private String adminBearer;

    private String adminAuth() {
        if (adminBearer == null) {
            adminBearer = "Bearer " + jwtService.issueToken(
                    new AuthenticatedUser(UUID.randomUUID(), "monitor-admin@test.local", UserRole.ROLE_ADMIN)
            ).token();
        }
        return adminBearer;
    }

    private String submitJobJson(String name, String jobType, int maxRetries, long timeoutMs, String dependencyId)
            throws Exception {
        String deps = dependencyId == null ? "[]" : "[\"" + dependencyId + "\"]";
        String body = """
                {
                  "name": "%s",
                  "jobType": "%s",
                  "priority": 5,
                  "estimatedDurationMs": 50,
                  "maxRetries": %d,
                  "timeoutMs": %d,
                  "dependencyIds": %s
                }
                """.formatted(name, jobType, maxRetries, timeoutMs, deps);

        MvcResult res = mockMvc.perform(post("/api/jobs")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("id").asText();
    }

    private void awaitStatus(String jobId, String expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (System.nanoTime() < deadline) {
            MvcResult res = mockMvc.perform(get("/api/jobs/{id}", jobId)
                            .header(HttpHeaders.AUTHORIZATION, adminAuth()))
                    .andExpect(status().isOk())
                    .andReturn();
            if (expected.equals(objectMapper.readTree(res.getResponse().getContentAsString()).get("status").asText())) {
                return;
            }
            Thread.sleep(15);
        }
        throw new AssertionError("Job " + jobId + " did not reach " + expected);
    }

    @Test
    void monitoringEndpointsAndMicrometerMetersShouldTrackLiveWorkersQueuesAndLifecycleCounts() throws Exception {
        String parentId = submitJobJson("parent-blocker", "BLOCKING_WORK", 0, 5000, null);
        assertThat(barrierEntered.await(2, TimeUnit.SECONDS)).isTrue();

        // Dependent child enters WAITING while parent occupies 1 of 2 worker slots
        String childId = submitJobJson("waiting-child", "NOOP", 0, 5000, parentId);

        mockMvc.perform(get("/api/scheduler/monitoring/workers")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalWorkers").value(2))
                .andExpect(jsonPath("$.activeWorkers").value(1))
                .andExpect(jsonPath("$.availableWorkers").value(1));

        mockMvc.perform(get("/api/scheduler/monitoring/queue")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.waitingQueueSize").value(1))
                .andExpect(jsonPath("$.readyQueueSize").value(0));

        assertThat(meterRegistry.get(MicrometerSchedulerMetrics.METRIC_WORKERS_ACTIVE).gauge().value()).isEqualTo(1.0);
        assertThat(meterRegistry.get(MicrometerSchedulerMetrics.METRIC_WORKERS_AVAILABLE).gauge().value()).isEqualTo(1.0);
        assertThat(meterRegistry.get(MicrometerSchedulerMetrics.METRIC_WORKERS_TOTAL).gauge().value()).isEqualTo(2.0);
        assertThat(meterRegistry.get(MicrometerSchedulerMetrics.METRIC_QUEUE_WAITING_SIZE).gauge().value()).isEqualTo(1.0);

        // Release parent -> both parent and child complete
        barrierRelease.countDown();
        awaitStatus(parentId, "COMPLETED");
        awaitStatus(childId, "COMPLETED");

        // Trigger a retryable failure that recovers on attempt 2, a timeout failure, and a permanent failure
        String retriedId = submitJobJson("transient-retry", "FAIL_ONCE", 1, 5000, null);
        awaitStatus(retriedId, "COMPLETED");

        String timeoutId = submitJobJson("timeout-job", "SLOW_TIMEOUT", 0, 60, null);
        awaitStatus(timeoutId, "FAILED");

        String failId = submitJobJson("fail-job", "ALWAYS_FAIL", 0, 5000, null);
        awaitStatus(failId, "FAILED");

        // Verify Micrometer counters and timers
        assertThat(meterRegistry.get(MicrometerSchedulerMetrics.METRIC_JOBS_SUBMITTED).counter().count())
                .isEqualTo(5.0);
        assertThat(meterRegistry.get(MicrometerSchedulerMetrics.METRIC_JOBS_COMPLETED).counter().count())
                .isEqualTo(3.0);
        assertThat(meterRegistry.get(MicrometerSchedulerMetrics.METRIC_JOBS_RETRIED).counter().count())
                .isEqualTo(1.0);
        assertThat(meterRegistry.get(MicrometerSchedulerMetrics.METRIC_JOBS_TIMED_OUT).counter().count())
                .isEqualTo(1.0);
        assertThat(meterRegistry.get(MicrometerSchedulerMetrics.METRIC_JOBS_FAILED).counter().count())
                .isEqualTo(2.0);
        assertThat(meterRegistry.get(MicrometerSchedulerMetrics.METRIC_EXECUTION_DURATION).timer().count())
                .isGreaterThanOrEqualTo(6L);
        assertThat(meterRegistry.get(MicrometerSchedulerMetrics.METRIC_QUEUE_WAIT_DURATION).timer().count())
                .isGreaterThanOrEqualTo(6L);
        assertThat(meterRegistry.get(MicrometerSchedulerMetrics.METRIC_WORKERS_ACTIVE).gauge().value()).isZero();
        assertThat(meterRegistry.get(MicrometerSchedulerMetrics.METRIC_WORKERS_AVAILABLE).gauge().value()).isEqualTo(2.0);

        // Ensure no high-cardinality jobId tags exist on any scheduler meter
        for (Meter meter : meterRegistry.getMeters()) {
            if (meter.getId().getName().startsWith("scheduler.")) {
                assertThat(meter.getId().getTag("jobId")).isNull();
                assertThat(meter.getId().getTag("job_id")).isNull();
            }
        }

        // Verify monitoring DTOs
        mockMvc.perform(get("/api/scheduler/monitoring/summary")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.engineRunning").value(true))
                .andExpect(jsonPath("$.cumulative.submittedJobs").value(5))
                .andExpect(jsonPath("$.cumulative.completedJobs").value(3))
                .andExpect(jsonPath("$.cumulative.failedJobs").value(2))
                .andExpect(jsonPath("$.cumulative.retriedJobs").value(1))
                .andExpect(jsonPath("$.cumulative.timedOutJobs").value(1))
                .andExpect(jsonPath("$.current.activeWorkers").value(0))
                .andExpect(jsonPath("$.current.availableWorkers").value(2))
                .andExpect(jsonPath("$.current.totalWorkers").value(2));

        mockMvc.perform(get("/api/scheduler/monitoring/metrics")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cumulative.submittedJobs").value(5))
                .andExpect(jsonPath("$.cumulative.executionAttemptsRecorded").value(6))
                .andExpect(jsonPath("$.current.readyQueueSize").value(0))
                .andExpect(jsonPath("$.current.waitingQueueSize").value(0));
    }

    @Test
    void actuatorEndpointsShouldExposeHealthInfoMetricsAndPrometheusWithoutSensitiveEndpoints() throws Exception {
        mockMvc.perform(post("/api/jobs")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "actuator-probe",
                                  "jobType": "NOOP"
                                }
                                """))
                .andExpect(status().isCreated());

        MvcResult healthRes = mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.components.scheduler.status").value("UP"))
                .andReturn();
        JsonNode healthJson = objectMapper.readTree(healthRes.getResponse().getContentAsString());
        assertThat(healthJson.path("components").path("scheduler").has("details")).isFalse();

        mockMvc.perform(get("/actuator/info")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.application.deploymentScope").value("single-instance"));

        mockMvc.perform(get("/actuator/metrics")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.names").isArray());

        mockMvc.perform(get("/actuator/metrics/scheduler.jobs.submitted")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.measurements[0].value").value(1.0));

        mockMvc.perform(get("/actuator/prometheus")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth()))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("scheduler_jobs_submitted_total")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("scheduler_workers_active")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("scheduler_workers ")));

        // Sensitive endpoints remain unexposed (404 even for ROLE_ADMIN)
        mockMvc.perform(get("/actuator/env")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth()))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/actuator/configprops")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth()))
                .andExpect(status().isNotFound());
    }
}
