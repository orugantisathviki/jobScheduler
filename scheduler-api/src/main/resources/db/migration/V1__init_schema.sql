CREATE TABLE jobs (
    id                    UUID PRIMARY KEY,
    name                  VARCHAR(120) NOT NULL,
    job_type              VARCHAR(80)  NOT NULL,
    payload               TEXT         NOT NULL DEFAULT '',
    status                VARCHAR(20)  NOT NULL,
    priority              INTEGER      NOT NULL,
    estimated_duration_ms BIGINT       NOT NULL DEFAULT 0,
    submitted_at          TIMESTAMPTZ  NOT NULL,
    scheduled_at          TIMESTAMPTZ  NOT NULL,
    deadline              TIMESTAMPTZ  NULL,
    started_at            TIMESTAMPTZ  NULL,
    completed_at          TIMESTAMPTZ  NULL,
    retry_count           INTEGER      NOT NULL DEFAULT 0,
    max_retries           INTEGER      NOT NULL DEFAULT 0,
    timeout_ms            BIGINT       NOT NULL,
    execution_sequence    BIGINT       NOT NULL DEFAULT 0,
    execution_owner       VARCHAR(128) NULL,
    worker_id             VARCHAR(64)  NULL,
    lease_until           TIMESTAMPTZ  NULL,
    last_error            TEXT         NULL,
    version               BIGINT       NOT NULL DEFAULT 0,
    deleted_at            TIMESTAMPTZ  NULL,
    CONSTRAINT chk_jobs_priority CHECK (priority BETWEEN 1 AND 10),
    CONSTRAINT chk_jobs_estimated_duration CHECK (estimated_duration_ms >= 0),
    CONSTRAINT chk_jobs_retry_count CHECK (retry_count >= 0),
    CONSTRAINT chk_jobs_max_retries CHECK (max_retries >= 0),
    CONSTRAINT chk_jobs_timeout_ms CHECK (timeout_ms > 0),
    CONSTRAINT chk_jobs_execution_sequence CHECK (execution_sequence >= 0)
);

CREATE INDEX idx_jobs_status_scheduled_at
    ON jobs (status, scheduled_at)
    WHERE deleted_at IS NULL;

CREATE INDEX idx_jobs_job_type
    ON jobs (job_type)
    WHERE deleted_at IS NULL;

CREATE INDEX idx_jobs_deleted_at
    ON jobs (deleted_at);

CREATE TABLE job_dependencies (
    job_id          UUID NOT NULL REFERENCES jobs (id) ON DELETE RESTRICT,
    prerequisite_id UUID NOT NULL REFERENCES jobs (id) ON DELETE RESTRICT,
    PRIMARY KEY (job_id, prerequisite_id),
    CONSTRAINT chk_job_dependencies_no_self_loop CHECK (job_id <> prerequisite_id)
);

CREATE INDEX idx_job_dependencies_prerequisite_id
    ON job_dependencies (prerequisite_id);

CREATE TABLE job_execution_attempts (
    id             UUID PRIMARY KEY,
    job_id         UUID        NOT NULL REFERENCES jobs (id) ON DELETE RESTRICT,
    attempt_number INTEGER     NOT NULL,
    is_retry       BOOLEAN     NOT NULL,
    worker_id      VARCHAR(64) NOT NULL,
    started_at     TIMESTAMPTZ NOT NULL,
    finished_at    TIMESTAMPTZ NULL,
    outcome_status VARCHAR(30) NOT NULL,
    timed_out      BOOLEAN     NOT NULL DEFAULT FALSE,
    failure_reason TEXT        NULL,
    retry_decision VARCHAR(30) NOT NULL,
    next_retry_at  TIMESTAMPTZ NULL,
    CONSTRAINT chk_attempt_number CHECK (attempt_number >= 1),
    CONSTRAINT uq_job_execution_attempts_job_attempt UNIQUE (job_id, attempt_number)
);

CREATE INDEX idx_job_execution_attempts_job_id
    ON job_execution_attempts (job_id, attempt_number);

CREATE TABLE job_transitions (
    id          BIGSERIAL PRIMARY KEY,
    job_id      UUID        NOT NULL REFERENCES jobs (id) ON DELETE RESTRICT,
    from_status VARCHAR(20) NOT NULL,
    to_status   VARCHAR(20) NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL,
    reason      TEXT        NOT NULL DEFAULT ''
);

CREATE INDEX idx_job_transitions_job_occurred_at
    ON job_transitions (job_id, occurred_at);

CREATE TABLE scheduler_config (
    id                      VARCHAR(64) PRIMARY KEY,
    scheduling_policy       VARCHAR(20)      NOT NULL DEFAULT 'HYBRID',
    priority_weight         DOUBLE PRECISION NOT NULL DEFAULT 10.0,
    aging_rate_per_second   DOUBLE PRECISION NOT NULL DEFAULT 1.0,
    deadline_urgency_weight DOUBLE PRECISION NOT NULL DEFAULT 50.0,
    deadline_window_ms      BIGINT           NOT NULL DEFAULT 300000,
    worker_count            INTEGER          NOT NULL DEFAULT 4,
    failure_policy          VARCHAR(30)      NOT NULL DEFAULT 'FAIL_CASCADE',
    updated_at              TIMESTAMPTZ      NOT NULL DEFAULT NOW(),
    version                 BIGINT           NOT NULL DEFAULT 0,
    CONSTRAINT chk_scheduler_config_weights CHECK (
        priority_weight >= 0 AND aging_rate_per_second >= 0 AND deadline_urgency_weight >= 0
    ),
    CONSTRAINT chk_scheduler_config_window CHECK (deadline_window_ms > 0),
    CONSTRAINT chk_scheduler_config_workers CHECK (worker_count >= 1)
);
