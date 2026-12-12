package com.scheduler.api.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scheduler.api.repository.JobRepository;
import com.scheduler.core.execution.JobExecutionEngine;
import com.scheduler.core.execution.JobHandlerRegistry;
import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobId;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "scheduler.security.bootstrap-admin.email=admin@scheduler.local",
        "scheduler.security.bootstrap-admin.password=AdminPass123"
})
@AutoConfigureMockMvc
@AutoConfigureObservability
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class SecurityAndOwnershipIntegrationTest {

    @TestConfiguration
    static class SecurityTestHandlerConfig {
        @Bean
        AtomicInteger failOnceToggle() {
            return new AtomicInteger(0);
        }

        @Bean
        String registerSecurityTestHandler(JobHandlerRegistry registry, AtomicInteger failOnceToggle) {
            registry.register("FAIL_ONCE_SEC", ctx -> {
                if (failOnceToggle.incrementAndGet() == 1) {
                    throw new IllegalStateException("Transient failure for retry ownership test");
                }
            });
            return "registered";
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private JobExecutionEngine engine;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private Clock clock;

    private String registerAndLogin(String email, String password) throws Exception {
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "email": "%s",
                                  "password": "%s",
                                  "role": "ROLE_ADMIN"
                                }
                                """.formatted(email, password)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.role").value("ROLE_USER"))
                .andExpect(jsonPath("$.passwordHash").doesNotExist());

        return loginBearer(email, password);
    }

    private String loginBearer(String email, String password) throws Exception {
        MvcResult loginResult = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "email": "%s",
                                  "password": "%s"
                                }
                                """.formatted(email, password)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andReturn();
        JsonNode json = objectMapper.readTree(loginResult.getResponse().getContentAsString());
        return "Bearer " + json.get("accessToken").asText();
    }

    private String createJob(String bearer, String name, String jobType, Instant scheduledAt, String depId)
            throws Exception {
        String deps = depId == null ? "[]" : "[\"" + depId + "\"]";
        String sched = scheduledAt == null ? "" : ", \"scheduledAt\": \"" + scheduledAt + "\"";
        MvcResult res = mockMvc.perform(post("/api/jobs")
                        .header(HttpHeaders.AUTHORIZATION, bearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "%s",
                                  "jobType": "%s",
                                  "maxRetries": 0,
                                  "dependencyIds": %s
                                  %s
                                }
                                """.formatted(name, jobType, deps, sched)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("id").asText();
    }

    private void awaitJobStatus(String bearer, String jobId, String expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (System.nanoTime() < deadline) {
            MvcResult res = mockMvc.perform(get("/api/jobs/{id}", jobId)
                            .header(HttpHeaders.AUTHORIZATION, bearer))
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
    void registrationLoginPasswordHashingAndInvalidTokenRejection() throws Exception {
        String aliceBearer = registerAndLogin("  Alice@Example.com  ", "StrongPass1");

        // Normalized lowercase email stored with BCrypt hash (never plaintext), always ROLE_USER
        UserAccount alice = userRepository.findByEmailIgnoreCase("alice@example.com").orElseThrow();
        assertThat(alice.role()).isEqualTo(UserRole.ROLE_USER);
        assertThat(alice.passwordHash()).isNotEqualTo("StrongPass1");
        assertThat(passwordEncoder.matches("StrongPass1", alice.passwordHash())).isTrue();

        // Duplicate email (case-insensitive) returns 409 Conflict
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"ALICE@example.com\",\"password\":\"StrongPass1\"}"))
                .andExpect(status().isConflict());

        // Weak password rejected
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"weak@example.com\",\"password\":\"short\"}"))
                .andExpect(status().isBadRequest());

        // Invalid password vs nonexistent user return identical 401 message (no enumeration)
        String badPassBody = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"alice@example.com\",\"password\":\"WrongPass9\"}"))
                .andExpect(status().isUnauthorized())
                .andReturn().getResponse().getContentAsString();
        String missingUserBody = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"nobody@example.com\",\"password\":\"WrongPass9\"}"))
                .andExpect(status().isUnauthorized())
                .andReturn().getResponse().getContentAsString();

        assertThat(objectMapper.readTree(badPassBody).get("message").asText())
                .isEqualTo(objectMapper.readTree(missingUserBody).get("message").asText())
                .isEqualTo("Invalid credentials");

        // Valid token works
        mockMvc.perform(get("/api/jobs").header(HttpHeaders.AUTHORIZATION, aliceBearer))
                .andExpect(status().isOk());

        // Invalid signature rejected
        mockMvc.perform(get("/api/jobs").header(HttpHeaders.AUTHORIZATION, aliceBearer + "tamper"))
                .andExpect(status().isUnauthorized());

        // Expired token rejected
        SecurityProperties expiredProps = new SecurityProperties();
        expiredProps.getJwt().setSecret("test-only-ephemeral-jwt-signing-secret-minimum-32-bytes-long");
        expiredProps.getJwt().setIssuer("job-scheduler-api-test");
        expiredProps.getJwt().setExpirationMs(1000L);
        JwtService expiredIssuer = new JwtService(
                expiredProps, objectMapper, Clock.fixed(clock.instant().minusSeconds(120), clock.getZone()));
        String expiredToken = expiredIssuer.issueToken(
                new AuthenticatedUser(alice.id(), alice.email(), alice.role())).token();

        mockMvc.perform(get("/api/jobs").header(HttpHeaders.AUTHORIZATION, "Bearer " + expiredToken))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void roleAuthorizationAndStrictCrossUserIdorPrevention() throws Exception {
        // Anonymous requests blocked on protected endpoints, /actuator/health stays public
        mockMvc.perform(get("/actuator/health")).andExpect(status().isOk());
        mockMvc.perform(get("/api/jobs")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"anon\",\"jobType\":\"NOOP\"}"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/scheduler/monitoring/summary")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/actuator/info")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/actuator/metrics")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/actuator/prometheus")).andExpect(status().isUnauthorized());

        String aliceBearer = registerAndLogin("alice@example.com", "AlicePass1");
        String bobBearer = registerAndLogin("bob@example.com", "BobPass123");
        String adminBearer = loginBearer("admin@scheduler.local", "AdminPass123");

        // Normal USER cannot access monitoring or actuator admin endpoints (403 Forbidden)
        mockMvc.perform(get("/api/scheduler/monitoring/summary").header(HttpHeaders.AUTHORIZATION, aliceBearer))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/scheduler/queue").header(HttpHeaders.AUTHORIZATION, aliceBearer))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/scheduler/policy").header(HttpHeaders.AUTHORIZATION, aliceBearer)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"policy\":\"FCFS\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/actuator/info").header(HttpHeaders.AUTHORIZATION, aliceBearer))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/actuator/metrics").header(HttpHeaders.AUTHORIZATION, aliceBearer))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/actuator/prometheus").header(HttpHeaders.AUTHORIZATION, aliceBearer))
                .andExpect(status().isForbidden());

        // ADMIN can access monitoring and admin actuator endpoints
        mockMvc.perform(get("/api/scheduler/monitoring/summary").header(HttpHeaders.AUTHORIZATION, adminBearer))
                .andExpect(status().isOk());
        mockMvc.perform(get("/actuator/prometheus").header(HttpHeaders.AUTHORIZATION, adminBearer))
                .andExpect(status().isOk());

        // Bob creates a failing job (for retry test), a future waiting job (for update/cancel/delete), and a completed job
        String bobFailId = createJob(bobBearer, "bob-fail", "FAIL_ONCE_SEC", null, null);
        awaitJobStatus(bobBearer, bobFailId, "FAILED");

        String bobWaitingId = createJob(
                bobBearer, "bob-wait", "NOOP", Instant.now().plusSeconds(3600), null);

        // Alice creates her own job
        String aliceJobId = createJob(aliceBearer, "alice-ok", "NOOP", null, null);
        awaitJobStatus(aliceBearer, aliceJobId, "COMPLETED");

        // Alice lists ONLY her own jobs
        mockMvc.perform(get("/api/jobs").header(HttpHeaders.AUTHORIZATION, aliceBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(aliceJobId));

        // IDOR prevention: Alice gets uniform 404 Not Found (no existence oracle) on ALL of Bob's jobs/operations
        MvcResult crossGet = mockMvc.perform(get("/api/jobs/{id}", bobWaitingId)
                        .header(HttpHeaders.AUTHORIZATION, aliceBearer))
                .andExpect(status().isNotFound())
                .andReturn();
        MvcResult missingGet = mockMvc.perform(get("/api/jobs/{id}", UUID.randomUUID())
                        .header(HttpHeaders.AUTHORIZATION, aliceBearer))
                .andExpect(status().isNotFound())
                .andReturn();
        assertThat(objectMapper.readTree(crossGet.getResponse().getContentAsString()).get("status").asInt())
                .isEqualTo(objectMapper.readTree(missingGet.getResponse().getContentAsString()).get("status").asInt());

        mockMvc.perform(put("/api/jobs/{id}", bobWaitingId)
                        .header(HttpHeaders.AUTHORIZATION, aliceBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "hijack",
                                  "payload": "",
                                  "priority": 5,
                                  "estimatedDurationMs": 100,
                                  "maxRetries": 0,
                                  "timeoutMs": 5000
                                }
                                """))
                .andExpect(status().isNotFound());

        mockMvc.perform(post("/api/jobs/{id}/cancel", bobWaitingId)
                        .header(HttpHeaders.AUTHORIZATION, aliceBearer))
                .andExpect(status().isNotFound());

        mockMvc.perform(post("/api/jobs/{id}/retry", bobFailId)
                        .header(HttpHeaders.AUTHORIZATION, aliceBearer))
                .andExpect(status().isNotFound());

        mockMvc.perform(delete("/api/jobs/{id}", bobWaitingId)
                        .header(HttpHeaders.AUTHORIZATION, aliceBearer))
                .andExpect(status().isNotFound());

        mockMvc.perform(get("/api/jobs/{id}/executions", bobFailId)
                        .header(HttpHeaders.AUTHORIZATION, aliceBearer))
                .andExpect(status().isNotFound());

        // Cross-user dependency creation rejected with same error message as nonexistent UUID
        MvcResult crossDepRes = mockMvc.perform(post("/api/jobs")
                        .header(HttpHeaders.AUTHORIZATION, aliceBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "cross-user-dep",
                                  "jobType": "NOOP",
                                  "dependencyIds": ["%s"]
                                }
                                """.formatted(bobWaitingId)))
                .andExpect(status().isBadRequest())
                .andReturn();
        MvcResult missingDepRes = mockMvc.perform(post("/api/jobs")
                        .header(HttpHeaders.AUTHORIZATION, aliceBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "missing-dep",
                                  "jobType": "NOOP",
                                  "dependencyIds": ["%s"]
                                }
                                """.formatted(UUID.randomUUID())))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertThat(objectMapper.readTree(crossDepRes.getResponse().getContentAsString()).get("message").asText())
                .isEqualTo(objectMapper.readTree(missingDepRes.getResponse().getContentAsString()).get("message").asText());

        // Legacy ownerless job (ownerId == null) is inaccessible to Alice, accessible to ADMIN
        Job legacyOwnerless = Job.builder("legacy-system-job", "NOOP").submittedAt(Instant.now()).build();
        engine.submit(legacyOwnerless, j -> jobRepository.save(j));
        JobId legacyId = legacyOwnerless.getId();

        mockMvc.perform(get("/api/jobs/{id}", legacyId.value()).header(HttpHeaders.AUTHORIZATION, aliceBearer))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/jobs/{id}", legacyId.value()).header(HttpHeaders.AUTHORIZATION, adminBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ownerId").doesNotExist());

        // Bob can still retry his own failed job, and ADMIN can inspect all 4 jobs (Alice + Bob x2 + Legacy)
        mockMvc.perform(post("/api/jobs/{id}/retry", bobFailId).header(HttpHeaders.AUTHORIZATION, bobBearer))
                .andExpect(status().isOk());
        awaitJobStatus(bobBearer, bobFailId, "COMPLETED");

        mockMvc.perform(get("/api/jobs").header(HttpHeaders.AUTHORIZATION, adminBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(4));
    }

    @Test
    void bootstrapAdminNeverPromotesExistingUserAndRejectsMissingOrWeakPassword() {
        UserAccount existingUser = new UserAccount(
                UUID.randomUUID(),
                "existing-user@scheduler.local",
                passwordEncoder.encode("UserPass123"),
                UserRole.ROLE_USER,
                true,
                clock.instant(),
                clock.instant()
        );
        userRepository.createUser(existingUser);

        SecurityProperties promoteAttempt = new SecurityProperties();
        promoteAttempt.getBootstrapAdmin().setEmail("existing-user@scheduler.local");
        promoteAttempt.getBootstrapAdmin().setPassword("AdminPass123");
        new AdminBootstrapRunner(promoteAttempt, userRepository, passwordEncoder, clock)
                .run(new DefaultApplicationArguments());

        assertThat(userRepository.findByEmailIgnoreCase("existing-user@scheduler.local").orElseThrow().role())
                .isEqualTo(UserRole.ROLE_USER);

        SecurityProperties weakAdmin = new SecurityProperties();
        weakAdmin.getBootstrapAdmin().setEmail("weak-admin@scheduler.local");
        weakAdmin.getBootstrapAdmin().setPassword("weak");
        AdminBootstrapRunner runner = new AdminBootstrapRunner(weakAdmin, userRepository, passwordEncoder, clock);
        assertThatThrownBy(() -> runner.run(new DefaultApplicationArguments()))
                .isInstanceOf(IllegalStateException.class);
    }
}
