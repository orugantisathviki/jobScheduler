package com.scheduler.api.persistence;

import com.scheduler.api.persistence.entity.JobEntity;
import com.scheduler.api.persistence.jpa.JobJpaRepository;
import com.scheduler.api.security.AuthenticatedUser;
import com.scheduler.api.security.JwtService;
import com.scheduler.api.security.UserAccount;
import com.scheduler.api.security.UserRepository;
import com.scheduler.api.security.UserRole;
import com.scheduler.core.model.JobStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.UUID;

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "scheduler.worker-count=1",
        "scheduler.default-policy=PRIORITY",
        "scheduler.schedule-poll-interval-ms=60000"
})
@AutoConfigureMockMvc
class PostgresJobSummaryAndPaginationIntegrationTest extends PostgresTestSupport {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JobJpaRepository jobJpaRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JwtService jwtService;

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
    void emptyDatabaseShouldReturnZeroSummaryAndEmptyPagedResult() throws Exception {
        UserAccount user = createUser("empty-user@example.com", UserRole.ROLE_USER);
        UserAccount admin = createUser("empty-admin@example.com", UserRole.ROLE_ADMIN);

        mockMvc.perform(get("/api/jobs/summary")
                        .header(HttpHeaders.AUTHORIZATION, bearer(user)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalJobs").value(0))
                .andExpect(jsonPath("$.created").value(0))
                .andExpect(jsonPath("$.waiting").value(0))
                .andExpect(jsonPath("$.ready").value(0))
                .andExpect(jsonPath("$.running").value(0))
                .andExpect(jsonPath("$.completed").value(0))
                .andExpect(jsonPath("$.failed").value(0))
                .andExpect(jsonPath("$.cancelled").value(0));

        mockMvc.perform(get("/api/jobs/paged?page=0&size=10")
                        .header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(0))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(10))
                .andExpect(jsonPath("$.totalElements").value(0))
                .andExpect(jsonPath("$.totalPages").value(0))
                .andExpect(jsonPath("$.first").value(true))
                .andExpect(jsonPath("$.last").value(true));
    }

    @Test
    void summaryAndPaginationShouldScopeUsersIncludeOwnerlessForAdminAndExcludeSoftDeleted() throws Exception {
        UserAccount userA = createUser("user-a@example.com", UserRole.ROLE_USER);
        UserAccount userB = createUser("user-b@example.com", UserRole.ROLE_USER);
        UserAccount admin = createUser("admin@example.com", UserRole.ROLE_ADMIN);

        Instant base = Instant.parse("2026-06-01T10:00:00Z");

        // User A: 12 active jobs spanning all 7 statuses + 1 soft-deleted job (excluded)
        insertJob("a-created", "NOOP", JobStatus.CREATED, userA.id(), base.plusSeconds(1), null);
        insertJob("a-waiting", "NOOP", JobStatus.WAITING, userA.id(), base.plusSeconds(2), null);
        insertJob("a-ready-1", "REPORT", JobStatus.READY, userA.id(), base.plusSeconds(3), null);
        insertJob("a-ready-2", "REPORT", JobStatus.READY, userA.id(), base.plusSeconds(4), null);
        insertJob("a-running", "SLEEP", JobStatus.RUNNING, userA.id(), base.plusSeconds(5), null);
        insertJob("a-completed-1", "REPORT", JobStatus.COMPLETED, userA.id(), base.plusSeconds(6), null);
        insertJob("a-completed-2", "NOOP", JobStatus.COMPLETED, userA.id(), base.plusSeconds(7), null);
        insertJob("a-completed-3", "NOOP", JobStatus.COMPLETED, userA.id(), base.plusSeconds(8), null);
        insertJob("a-failed-1", "SLEEP", JobStatus.FAILED, userA.id(), base.plusSeconds(9), null);
        insertJob("a-failed-2", "REPORT", JobStatus.FAILED, userA.id(), base.plusSeconds(10), null);
        insertJob("a-cancelled-1", "NOOP", JobStatus.CANCELLED, userA.id(), base.plusSeconds(11), null);
        insertJob("a-cancelled-2", "REPORT", JobStatus.CANCELLED, userA.id(), base.plusSeconds(12), null);
        insertJob("a-deleted", "REPORT", JobStatus.FAILED, userA.id(), base.plusSeconds(13), base.plusSeconds(99));

        // User B: 2 active jobs
        insertJob("b-completed", "NOOP", JobStatus.COMPLETED, userB.id(), base.plusSeconds(20), null);
        insertJob("b-failed", "SLEEP", JobStatus.FAILED, userB.id(), base.plusSeconds(21), null);

        // Legacy ownerless job (visible to admin only) + deleted ownerless job (excluded everywhere)
        insertJob("legacy-ownerless", "CLEANUP", JobStatus.COMPLETED, null, base.plusSeconds(22), null);
        insertJob("legacy-deleted", "CLEANUP", JobStatus.FAILED, null, base.plusSeconds(23), base.plusSeconds(99));

        // Unauthenticated requests are rejected
        mockMvc.perform(get("/api/jobs/summary")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/jobs/paged")).andExpect(status().isUnauthorized());

        // User A summary: strictly 12 active User A jobs across statuses (soft-deleted & other owners excluded)
        mockMvc.perform(get("/api/jobs/summary")
                        .header(HttpHeaders.AUTHORIZATION, bearer(userA)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalJobs").value(12))
                .andExpect(jsonPath("$.created").value(1))
                .andExpect(jsonPath("$.waiting").value(1))
                .andExpect(jsonPath("$.ready").value(2))
                .andExpect(jsonPath("$.running").value(1))
                .andExpect(jsonPath("$.completed").value(3))
                .andExpect(jsonPath("$.failed").value(2))
                .andExpect(jsonPath("$.cancelled").value(2));

        // User B summary: strictly 2 active User B jobs
        mockMvc.perform(get("/api/jobs/summary")
                        .header(HttpHeaders.AUTHORIZATION, bearer(userB)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalJobs").value(2))
                .andExpect(jsonPath("$.completed").value(1))
                .andExpect(jsonPath("$.failed").value(1));

        // Admin summary: 12 (A) + 2 (B) + 1 (legacy ownerless) = 15 active jobs
        mockMvc.perform(get("/api/jobs/summary")
                        .header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalJobs").value(15))
                .andExpect(jsonPath("$.created").value(1))
                .andExpect(jsonPath("$.waiting").value(1))
                .andExpect(jsonPath("$.ready").value(2))
                .andExpect(jsonPath("$.running").value(1))
                .andExpect(jsonPath("$.completed").value(5))
                .andExpect(jsonPath("$.failed").value(3))
                .andExpect(jsonPath("$.cancelled").value(2));

        // User A multi-page pagination (12 items, page size 5 -> 3 pages: 5, 5, 2)
        mockMvc.perform(get("/api/jobs/paged?page=0&size=5")
                        .header(HttpHeaders.AUTHORIZATION, bearer(userA)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(5))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(5))
                .andExpect(jsonPath("$.totalElements").value(12))
                .andExpect(jsonPath("$.totalPages").value(3))
                .andExpect(jsonPath("$.first").value(true))
                .andExpect(jsonPath("$.last").value(false))
                // Sorted descending by submittedAt -> newest User A active job first
                .andExpect(jsonPath("$.content[0].name").value("a-cancelled-2"))
                .andExpect(jsonPath("$.content[*].name", not(hasItem("a-deleted"))))
                .andExpect(jsonPath("$.content[*].name", not(hasItem("b-completed"))))
                .andExpect(jsonPath("$.content[*].name", not(hasItem("legacy-ownerless"))));

        mockMvc.perform(get("/api/jobs/paged?page=2&size=5")
                        .header(HttpHeaders.AUTHORIZATION, bearer(userA)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(2))
                .andExpect(jsonPath("$.page").value(2))
                .andExpect(jsonPath("$.totalElements").value(12))
                .andExpect(jsonPath("$.totalPages").value(3))
                .andExpect(jsonPath("$.first").value(false))
                .andExpect(jsonPath("$.last").value(true))
                .andExpect(jsonPath("$.content[1].name").value("a-created"));

        // Filtered pagination for User A: jobType=REPORT -> 5 items across User A only
        mockMvc.perform(get("/api/jobs/paged?jobType=report&page=0&size=3")
                        .header(HttpHeaders.AUTHORIZATION, bearer(userA)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(3))
                .andExpect(jsonPath("$.totalElements").value(5))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.first").value(true))
                .andExpect(jsonPath("$.last").value(false));

        // Admin paged query sees ownerless legacy job and all users, excluding soft-deleted jobs
        mockMvc.perform(get("/api/jobs/paged?page=0&size=5")
                        .header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(15))
                .andExpect(jsonPath("$.totalPages").value(3))
                .andExpect(jsonPath("$.content[0].name").value("legacy-ownerless"))
                .andExpect(jsonPath("$.content[0].ownerId").isEmpty())
                .andExpect(jsonPath("$.content[*].name", not(hasItem("legacy-deleted"))));

        // Legacy array endpoint GET /api/jobs remains a plain JSON array
        mockMvc.perform(get("/api/jobs?page=0&size=3")
                        .header(HttpHeaders.AUTHORIZATION, bearer(userA)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$.length()").value(3));

        // Invalid page / size parameters rejected cleanly
        mockMvc.perform(get("/api/jobs/paged?page=-1&size=10")
                        .header(HttpHeaders.AUTHORIZATION, bearer(userA)))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/jobs/paged?page=0&size=101")
                        .header(HttpHeaders.AUTHORIZATION, bearer(userA)))
                .andExpect(status().isBadRequest());
    }

    private UserAccount createUser(String email, UserRole role) {
        Instant now = Instant.now();
        return userRepository.createUser(new UserAccount(
                UUID.randomUUID(),
                email,
                passwordEncoder.encode("StrongPass123"),
                role,
                true,
                now,
                now
        ));
    }

    private String bearer(UserAccount user) {
        return "Bearer " + jwtService.issueToken(
                new AuthenticatedUser(user.id(), user.email(), user.role())).token();
    }

    private void insertJob(
            String name,
            String jobType,
            JobStatus status,
            UUID ownerId,
            Instant submittedAt,
            Instant deletedAt
    ) {
        JobEntity entity = new JobEntity();
        entity.setId(UUID.randomUUID());
        entity.setName(name);
        entity.setJobType(jobType);
        entity.setPayload("");
        entity.setStatus(status);
        entity.setPriority(5);
        entity.setEstimatedDurationMs(100);
        entity.setSubmittedAt(submittedAt);
        entity.setScheduledAt(submittedAt);
        if (status == JobStatus.RUNNING) {
            entity.setStartedAt(submittedAt.plusMillis(100));
            entity.setExecutionSequence(1L);
        } else if (status == JobStatus.COMPLETED || status == JobStatus.CANCELLED || status == JobStatus.FAILED) {
            entity.setStartedAt(submittedAt.plusMillis(100));
            entity.setCompletedAt(submittedAt.plusMillis(500));
            entity.setExecutionSequence(1L);
        } else {
            entity.setExecutionSequence(0L);
        }
        entity.setRetryCount(0);
        entity.setMaxRetries(1);
        entity.setTimeoutMs(5000);
        entity.setOwnerId(ownerId);
        entity.setDeletedAt(deletedAt);
        jobJpaRepository.saveAndFlush(entity);
    }
}
