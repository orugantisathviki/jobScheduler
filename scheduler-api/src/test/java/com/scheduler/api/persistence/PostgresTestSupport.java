package com.scheduler.api.persistence;

import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Shared real-PostgreSQL test harness using Testcontainers when Docker is available,
 * or a local PostgreSQL instance when {@code TEST_DB_URL} is set in the environment.
 * Never falls back to H2.
 */
@ExtendWith(PostgresTestSupport.PostgresAvailableCondition.class)
public abstract class PostgresTestSupport {

    private static final String LOCAL_DB_URL = System.getenv("TEST_DB_URL");
    private static final String LOCAL_DB_USER = System.getenv("TEST_DB_USERNAME");
    private static final String LOCAL_DB_PASSWORD = System.getenv("TEST_DB_PASSWORD");

    private static PostgreSQLContainer<?> postgresContainer;

    private static synchronized PostgreSQLContainer<?> getOrStartContainer() {
        if (postgresContainer == null) {
            postgresContainer = new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("job_scheduler_test")
                    .withUsername("scheduler_test")
                    .withPassword("scheduler_test");
            postgresContainer.start();
        }
        return postgresContainer;
    }

    @DynamicPropertySource
    static void registerPostgresProperties(DynamicPropertyRegistry registry) {
        if (hasLocalPostgresOverride()) {
            registry.add("spring.datasource.url", () -> LOCAL_DB_URL);
            registry.add("spring.datasource.username", () -> LOCAL_DB_USER != null ? LOCAL_DB_USER : "");
            registry.add("spring.datasource.password", () -> LOCAL_DB_PASSWORD != null ? LOCAL_DB_PASSWORD : "");
        } else if (isDockerAvailable()) {
            PostgreSQLContainer<?> container = getOrStartContainer();
            registry.add("spring.datasource.url", container::getJdbcUrl);
            registry.add("spring.datasource.username", container::getUsername);
            registry.add("spring.datasource.password", container::getPassword);
        }
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("scheduler.persistence.enabled", () -> "true");
        registry.add("spring.autoconfigure.exclude", () -> "");
    }

    static boolean hasLocalPostgresOverride() {
        return LOCAL_DB_URL != null && !LOCAL_DB_URL.isBlank();
    }

    static boolean isDockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (Throwable ex) {
            return false;
        }
    }

    @Target(ElementType.TYPE)
    @Retention(RetentionPolicy.RUNTIME)
    public @interface RequiresRealPostgres {
    }

    public static final class PostgresAvailableCondition implements ExecutionCondition {
        @Override
        public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
            if (hasLocalPostgresOverride() || isDockerAvailable()) {
                return ConditionEvaluationResult.enabled("Real PostgreSQL available");
            }
            return ConditionEvaluationResult.disabled(
                    "Docker is unavailable and TEST_DB_URL is not configured; skipping real PostgreSQL integration tests");
        }
    }
}
