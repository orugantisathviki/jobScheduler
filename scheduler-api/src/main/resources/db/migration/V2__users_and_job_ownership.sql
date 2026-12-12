CREATE TABLE users (
    id            UUID PRIMARY KEY,
    email         VARCHAR(320) NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    role          VARCHAR(30)  NOT NULL,
    enabled       BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at    TIMESTAMPTZ  NOT NULL,
    updated_at    TIMESTAMPTZ  NOT NULL,
    CONSTRAINT uq_users_email UNIQUE (email),
    CONSTRAINT chk_users_role CHECK (role IN ('ROLE_USER', 'ROLE_ADMIN'))
);

ALTER TABLE jobs
    ADD COLUMN owner_id UUID NULL REFERENCES users (id) ON DELETE RESTRICT;

CREATE INDEX idx_jobs_owner_id_submitted_at
    ON jobs (owner_id, submitted_at DESC)
    WHERE deleted_at IS NULL;
