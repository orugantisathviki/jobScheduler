package com.scheduler.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scheduler.api.security.AuthenticatedUser;
import com.scheduler.api.security.JwtService;
import com.scheduler.api.security.UserRole;
import com.scheduler.core.execution.JobHandlerRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class JobApiIntegrationTest {

    @TestConfiguration
    static class TestHandlerConfig {
        @Bean
        CountDownLatch blockerReleaseLatch() {
            return new CountDownLatch(1);
        }

        @Bean
        AtomicInteger failOnceCounter() {
            return new AtomicInteger(0);
        }

        @Bean
        String registerTestHandlers(
                JobHandlerRegistry registry,
                CountDownLatch blockerReleaseLatch,
                AtomicInteger failOnceCounter
        ) {
            registry.register("FAIL_FIRST_ATTEMPT", ctx -> {
                if (failOnceCounter.incrementAndGet() == 1) {
                    throw new IllegalStateException("Simulated first attempt failure");
                }
            });
            registry.register("HOLD_UNTIL_RELEASED", ctx -> {
                while (blockerReleaseLatch.getCount() > 0 && !ctx.isCancellationRequested()) {
                    blockerReleaseLatch.await(20, TimeUnit.MILLISECONDS);
                }
                ctx.throwIfCancelled();
            });
            return "registered";
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private CountDownLatch blockerReleaseLatch;

    @Autowired
    private JwtService jwtService;

    private String adminToken;

    private String adminBearer() {
        if (adminToken == null) {
            adminToken = "Bearer " + jwtService.issueToken(
                    new AuthenticatedUser(UUID.randomUUID(), "api-admin@test.local", UserRole.ROLE_ADMIN)
            ).token();
        }
        return adminToken;
    }

    private String awaitJobStatus(String jobId, String expectedStatus) throws Exception {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (System.nanoTime() < deadlineNanos) {
            MvcResult res = mockMvc.perform(get("/api/jobs/{id}", jobId)
                            .header(HttpHeaders.AUTHORIZATION, adminBearer()))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode node = objectMapper.readTree(res.getResponse().getContentAsString());
            if (expectedStatus.equals(node.get("status").asText())) {
                return res.getResponse().getContentAsString();
            }
            Thread.sleep(15);
        }
        throw new AssertionError("Timed out waiting for job " + jobId + " to reach " + expectedStatus);
    }

    @Test
    void shouldCreateGetListAndReadExecutionsForCompletedJob() throws Exception {
        String body = """
                {
                  "name": "daily-noop",
                  "jobType": "NOOP",
                  "payload": "hello",
                  "priority": 8,
                  "estimatedDurationMs": 250,
                  "maxRetries": 1,
                  "timeoutMs": 5000
                }
                """;

        MvcResult createdResult = mockMvc.perform(post("/api/jobs")
                        .header(HttpHeaders.AUTHORIZATION, adminBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(header().exists("Location"))
                .andExpect(jsonPath("$.name").value("daily-noop"))
                .andExpect(jsonPath("$.priority").value(8))
                .andReturn();

        String id = objectMapper.readTree(createdResult.getResponse().getContentAsString()).get("id").asText();
        awaitJobStatus(id, "COMPLETED");

        mockMvc.perform(get("/api/jobs").param("status", "COMPLETED").param("jobType", "NOOP")
                        .header(HttpHeaders.AUTHORIZATION, adminBearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(id))
                .andExpect(jsonPath("$[0].status").value("COMPLETED"));

        mockMvc.perform(get("/api/jobs/{id}/executions", id)
                        .header(HttpHeaders.AUTHORIZATION, adminBearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].attemptNumber").value(1))
                .andExpect(jsonPath("$[0].retry").value(false))
                .andExpect(jsonPath("$[0].outcomeStatus").value("COMPLETED"));
    }

    @Test
    void shouldValidateInputsAndHandleMissingJobsCleanly() throws Exception {
        String invalidBody = """
                {
                  "name": "   ",
                  "jobType": "",
                  "priority": 99
                }
                """;

        mockMvc.perform(post("/api/jobs")
                        .header(HttpHeaders.AUTHORIZATION, adminBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(invalidBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.name").exists())
                .andExpect(jsonPath("$.fieldErrors.jobType").exists())
                .andExpect(jsonPath("$.fieldErrors.priority").exists());

        String missingDepBody = """
                {
                  "name": "orphan",
                  "jobType": "NOOP",
                  "dependencyIds": ["%s"]
                }
                """.formatted(UUID.randomUUID());

        mockMvc.perform(post("/api/jobs")
                        .header(HttpHeaders.AUTHORIZATION, adminBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(missingDepBody))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get("/api/jobs/{id}", UUID.randomUUID())
                        .header(HttpHeaders.AUTHORIZATION, adminBearer()))
                .andExpect(status().isNotFound());

        mockMvc.perform(get("/api/jobs/not-a-uuid")
                        .header(HttpHeaders.AUTHORIZATION, adminBearer()))
                .andExpect(status().isBadRequest());
    }

    @Test
    void shouldUpdateWaitingJobAndDeleteWhenNotRunning() throws Exception {
        Instant futureSchedule = Instant.now().plusSeconds(3600);
        String createBody = """
                {
                  "name": "future-job",
                  "jobType": "NOOP",
                  "priority": 3,
                  "scheduledAt": "%s"
                }
                """.formatted(futureSchedule);

        MvcResult createdResult = mockMvc.perform(post("/api/jobs")
                        .header(HttpHeaders.AUTHORIZATION, adminBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("WAITING"))
                .andReturn();

        String id = objectMapper.readTree(createdResult.getResponse().getContentAsString()).get("id").asText();

        String updateBody = """
                {
                  "name": "updated-future-job",
                  "payload": "v2",
                  "priority": 9,
                  "estimatedDurationMs": 1200,
                  "scheduledAt": "%s",
                  "maxRetries": 2,
                  "timeoutMs": 10000
                }
                """.formatted(futureSchedule.plusSeconds(60));

        mockMvc.perform(put("/api/jobs/{id}", id)
                        .header(HttpHeaders.AUTHORIZATION, adminBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("updated-future-job"))
                .andExpect(jsonPath("$.priority").value(9))
                .andExpect(jsonPath("$.maxRetries").value(2));

        mockMvc.perform(delete("/api/jobs/{id}", id)
                        .header(HttpHeaders.AUTHORIZATION, adminBearer()))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/api/jobs/{id}", id)
                        .header(HttpHeaders.AUTHORIZATION, adminBearer()))
                .andExpect(status().isNotFound());
    }

    @Test
    void shouldManuallyRetryFailedJobAndRejectRetryOnCompletedJob() throws Exception {
        String createBody = """
                {
                  "name": "fail-then-retry",
                  "jobType": "FAIL_FIRST_ATTEMPT",
                  "maxRetries": 0
                }
                """;

        MvcResult res = mockMvc.perform(post("/api/jobs")
                        .header(HttpHeaders.AUTHORIZATION, adminBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andReturn();

        String id = objectMapper.readTree(res.getResponse().getContentAsString()).get("id").asText();
        awaitJobStatus(id, "FAILED");

        mockMvc.perform(post("/api/jobs/{id}/retry", id)
                        .header(HttpHeaders.AUTHORIZATION, adminBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Operator retry\"}"))
                .andExpect(status().isOk());

        awaitJobStatus(id, "COMPLETED");

        mockMvc.perform(get("/api/jobs/{id}/executions", id)
                        .header(HttpHeaders.AUTHORIZATION, adminBearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));

        mockMvc.perform(post("/api/jobs/{id}/retry", id)
                        .header(HttpHeaders.AUTHORIZATION, adminBearer()))
                .andExpect(status().isConflict());
    }

    @Test
    void shouldInspectQueueWorkersMetricsSwitchPolicyAndCancelRunningJob() throws Exception {
        // Occupy both workers with HOLD_UNTIL_RELEASED jobs so queued job stays visible in queue
        String holdBody = """
                {
                  "name": "hold-worker",
                  "jobType": "HOLD_UNTIL_RELEASED",
                  "priority": 5
                }
                """;
        String id1 = objectMapper.readTree(mockMvc.perform(post("/api/jobs")
                        .header(HttpHeaders.AUTHORIZATION, adminBearer())
                        .contentType(MediaType.APPLICATION_JSON).content(holdBody))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).get("id").asText();
        String id2 = objectMapper.readTree(mockMvc.perform(post("/api/jobs")
                        .header(HttpHeaders.AUTHORIZATION, adminBearer())
                        .contentType(MediaType.APPLICATION_JSON).content(holdBody))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).get("id").asText();

        awaitJobStatus(id1, "RUNNING");
        awaitJobStatus(id2, "RUNNING");

        // Deleting a RUNNING job must return 409 Conflict
        mockMvc.perform(delete("/api/jobs/{id}", id1)
                        .header(HttpHeaders.AUTHORIZATION, adminBearer()))
                .andExpect(status().isConflict());

        // Third job stays queued because both workers are busy
        String queuedBody = """
                {
                  "name": "queued-noop",
                  "jobType": "NOOP",
                  "priority": 10
                }
                """;
        mockMvc.perform(post("/api/jobs")
                        .header(HttpHeaders.AUTHORIZATION, adminBearer())
                        .contentType(MediaType.APPLICATION_JSON).content(queuedBody))
                .andExpect(status().isCreated());

        mockMvc.perform(get("/api/scheduler/queue")
                        .header(HttpHeaders.AUTHORIZATION, adminBearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.activePolicy").value("PRIORITY"))
                .andExpect(jsonPath("$.size").value(1))
                .andExpect(jsonPath("$.jobs[0].name").value("queued-noop"));

        mockMvc.perform(get("/api/scheduler/workers")
                        .header(HttpHeaders.AUTHORIZATION, adminBearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalWorkers").value(2))
                .andExpect(jsonPath("$.activeWorkers").value(2))
                .andExpect(jsonPath("$.availableWorkers").value(0));

        mockMvc.perform(get("/api/scheduler/metrics")
                        .header(HttpHeaders.AUTHORIZATION, adminBearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalJobs").value(3))
                .andExpect(jsonPath("$.runningJobs").value(2))
                .andExpect(jsonPath("$.readyJobs").value(1));

        mockMvc.perform(put("/api/scheduler/policy")
                        .header(HttpHeaders.AUTHORIZATION, adminBearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"policy\":\"HYBRID\",\"priorityWeight\":12.0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.activePolicy").value("HYBRID"));

        // Cancel id1 and release id2
        mockMvc.perform(post("/api/jobs/{id}/cancel", id1)
                        .header(HttpHeaders.AUTHORIZATION, adminBearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        // Re-cancelling a terminal CANCELLED job returns 409 Conflict
        mockMvc.perform(post("/api/jobs/{id}/cancel", id1)
                        .header(HttpHeaders.AUTHORIZATION, adminBearer()))
                .andExpect(status().isConflict());

        blockerReleaseLatch.countDown();
        awaitJobStatus(id2, "COMPLETED");
    }

    @Test
    void shouldReturnAccurateSummaryAndPagedEnvelopeInMemoryMode() throws Exception {
        for (int i = 0; i < 3; i++) {
            mockMvc.perform(post("/api/jobs")
                            .header(HttpHeaders.AUTHORIZATION, adminBearer())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"name\":\"mem-job-" + i + "\",\"jobType\":\"NOOP\"}"))
                    .andExpect(status().isCreated());
        }

        mockMvc.perform(get("/api/jobs/summary")
                        .header(HttpHeaders.AUTHORIZATION, adminBearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalJobs").value(3));

        mockMvc.perform(get("/api/jobs/paged?page=0&size=2")
                        .header(HttpHeaders.AUTHORIZATION, adminBearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(2))
                .andExpect(jsonPath("$.totalElements").value(3))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.first").value(true))
                .andExpect(jsonPath("$.last").value(false));
    }
}
