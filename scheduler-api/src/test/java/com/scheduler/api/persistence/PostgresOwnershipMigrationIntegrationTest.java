package com.scheduler.api.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.scheduler.api.persistence.entity.JobEntity;
import com.scheduler.api.persistence.entity.JobExecutionAttemptEntity;
import com.scheduler.api.persistence.entity.JobTransitionEntity;
import com.scheduler.api.persistence.jpa.JobExecutionAttemptJpaRepository;
import com.scheduler.api.persistence.jpa.JobJpaRepository;
import com.scheduler.api.persistence.jpa.JobTransitionJpaRepository;
import com.scheduler.api.repository.JobRepository;
import com.scheduler.api.security.UserAccount;
import com.scheduler.api.security.UserRepository;
import com.scheduler.api.security.UserRole;
import com.scheduler.core.model.JobId;
import com.scheduler.core.model.JobStatus;
import com.scheduler.core.model.RetryDecision;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "scheduler.worker-count=1",
        "scheduler.default-policy=FCFS",
        "scheduler.schedule-poll-interval-ms=20"
})
@AutoConfigureMockMvc
class PostgresOwnershipMigrationIntegrationTest extends PostgresTestSupport {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JobJpaRepository jobJpaRepository;

    @Autowired
    private JobExecutionAttemptJpaRepository attemptJpaRepository;

    @Autowired
    private JobTransitionJpaRepository transitionJpaRepository;

    @BeforeEach
    @AfterEach
    void cleanDatabase() {
        jdbcTemplate.execute("DELETE FROM job_transitions");
        jdbcTemplate.execute("DELETE FROM job_execution_attempts");
        jdbcTemplate.execute("DELETE FROM job_dependencies");
        jdbcTemplate.execute("DELETE FROM jobs");
        jdbcTemplate.execute("DELETE FROM users");
        jdbcTemplate.execute("DELETE FROM scheduler_config");
    }

    @Test
    void flywayV2ShouldPreserveOwnerlessJobsAndEnforcePostgresOwnershipIsolation() throws Exception {
        // Confirm Flyway applied both V1 and V2 successfully against PostgreSQL
        List<String> versions = jdbcTemplate.queryForList(
                "SELECT version FROM flyway_schema_history WHERE success = true ORDER BY installed_rank",
                String.class);
        assertThat(versions).contains("1", "2");

        // Seed a legacy ownerless job with existing audit history (owner_id IS NULL)
        UUID legacyJobId = UUID.randomUUID();
        Instant past = Instant.now().minusSeconds(30);
        JobEntity legacyEntity = new JobEntity();
        legacyEntity.setId(legacyJobId);
        legacyEntity.setName("legacy-pre-migration");
        legacyEntity.setJobType("NOOP");
        legacyEntity.setPayload("");
        legacyEntity.setStatus(JobStatus.COMPLETED);
        legacyEntity.setPriority(5);
        legacyEntity.setEstimatedDurationMs(10);
        legacyEntity.setSubmittedAt(past);
        legacyEntity.setScheduledAt(past);
        legacyEntity.setStartedAt(past.plusSeconds(1));
        legacyEntity.setCompletedAt(past.plusSeconds(2));
        legacyEntity.setRetryCount(0);
        legacyEntity.setMaxRetries(0);
        legacyEntity.setTimeoutMs(5000);
        legacyEntity.setExecutionSequence(1L);
        legacyEntity.setOwnerId(null);
        jobJpaRepository.saveAndFlush(legacyEntity);

        JobExecutionAttemptEntity legacyAttempt = new JobExecutionAttemptEntity();
        legacyAttempt.setId(UUID.randomUUID());
        legacyAttempt.setJobId(legacyJobId);
        legacyAttempt.setAttemptNumber(1);
        legacyAttempt.setRetry(false);
        legacyAttempt.setWorkerId("worker-1");
        legacyAttempt.setStartedAt(past.plusSeconds(1));
        legacyAttempt.setFinishedAt(past.plusSeconds(2));
        legacyAttempt.setOutcomeStatus("COMPLETED");
        legacyAttempt.setTimedOut(false);
        legacyAttempt.setRetryDecision(RetryDecision.NOT_APPLICABLE);
        attemptJpaRepository.saveAndFlush(legacyAttempt);

        JobTransitionEntity legacyTransition = new JobTransitionEntity();
        legacyTransition.setJobId(legacyJobId);
        legacyTransition.setFromStatus(JobStatus.RUNNING);
        legacyTransition.setToStatus(JobStatus.COMPLETED);
        legacyTransition.setOccurredAt(past.plusSeconds(2));
        legacyTransition.setReason("Completed prior to V2");
        transitionJpaRepository.saveAndFlush(legacyTransition);

        // Register Alice and Bob via API
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"pg-alice@example.com\",\"password\":\"AlicePass123\"}"))
                .andExpect(status().isCreated());
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"pg-bob@example.com\",\"password\":\"BobPass1234\"}"))
                .andExpect(status().isCreated());

        UserAccount alice = userRepository.findByEmailIgnoreCase("pg-alice@example.com").orElseThrow();
        UserAccount bob = userRepository.findByEmailIgnoreCase("pg-bob@example.com").orElseThrow();

        String aliceToken = objectMapper.readTree(mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"pg-alice@example.com\",\"password\":\"AlicePass123\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString())
                .get("accessToken").asText();

        String bobToken = objectMapper.readTree(mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"pg-bob@example.com\",\"password\":\"BobPass1234\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString())
                .get("accessToken").asText();

        // Provision an ADMIN directly in PostgreSQL and log in
        UserAccount pgAdmin = new UserAccount(
                UUID.randomUUID(),
                "pg-admin@example.com",
                alice.passwordHash(), // same BCrypt hash for deterministic login with AlicePass123
                UserRole.ROLE_ADMIN,
                true,
                Instant.now(),
                Instant.now()
        );
        userRepository.createUser(pgAdmin);
        String adminToken = objectMapper.readTree(mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"pg-admin@example.com\",\"password\":\"AlicePass123\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString())
                .get("accessToken").asText();

        // Bob submits a job persisted to PostgreSQL with owner_id = bob.id()
        MvcResult bobCreate = mockMvc.perform(post("/api/jobs")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"bob-pg-job\",\"jobType\":\"NOOP\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.ownerId").value(bob.id().toString()))
                .andReturn();
        UUID bobJobId = UUID.fromString(
                objectMapper.readTree(bobCreate.getResponse().getContentAsString()).get("id").asText());

        // Repository-level isolation directly on PostgreSQL
        assertThat(jobRepository.findByIdForOwner(new JobId(bobJobId), bob.id())).isPresent();
        assertThat(jobRepository.findByIdForOwner(new JobId(bobJobId), alice.id())).isEmpty();
        assertThat(jobRepository.findByIdForOwner(new JobId(legacyJobId), alice.id())).isEmpty();
        assertThat(jobRepository.findAllForOwner(null, null, alice.id())).isEmpty();
        assertThat(jobRepository.areAllOwnedBy(List.of(new JobId(bobJobId)), alice.id())).isFalse();
        assertThat(jobRepository.areAllOwnedBy(List.of(new JobId(legacyJobId)), alice.id())).isFalse();

        // REST API isolation: Alice cannot see legacy ownerless job or Bob's job
        mockMvc.perform(get("/api/jobs").header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        mockMvc.perform(get("/api/jobs/{id}", legacyJobId).header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/jobs/{id}", bobJobId).header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isNotFound());

        // Admin sees both legacy ownerless job + Bob's job, with legacy audit history intact
        mockMvc.perform(get("/api/jobs").header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));
        mockMvc.perform(get("/api/jobs/{id}/executions", legacyJobId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].outcomeStatus").value("COMPLETED"));

        // Verify persisted owner_id on Bob's job in SQL, preserved attempts/transitions on legacy job,
        // and that Bob's USER-owned job still executes to COMPLETED in PostgreSQL.
        UUID dbOwner = jdbcTemplate.queryForObject(
                "SELECT owner_id FROM jobs WHERE id = ?", UUID.class, bobJobId);
        assertThat(dbOwner).isEqualTo(bob.id());
        assertThat(transitionJpaRepository.findByJobIdOrderByOccurredAtAscIdAsc(legacyJobId)).hasSize(1);

        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(4);
        JobStatus bobStatus = JobStatus.CREATED;
        while (System.nanoTime() < deadline) {
            bobStatus = jobJpaRepository.findByIdAndDeletedAtIsNull(bobJobId).orElseThrow().getStatus();
            if (bobStatus == JobStatus.COMPLETED) {
                break;
            }
            Thread.sleep(15);
        }
        assertThat(bobStatus).isEqualTo(JobStatus.COMPLETED);
    }
}
