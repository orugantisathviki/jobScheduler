# Intelligent Job Scheduling and Execution Engine

A production-inspired, modular monolithic background job scheduling platform built in Java 21, inspired by Operating System scheduling algorithms.

## Architecture Overview

The project is organized into decoupled modules so the core scheduling engine remains completely independent of Spring Boot, JPA, and web frameworks:

- **`scheduler-core`**: Pure Java 21 domain model (`Job.reconstitute`), lifecycle state machine, scheduling policies, dependency DAG, worker pool, execution engine, retry manager, and framework-agnostic `JobPersistencePort`.
- **`scheduler-api`**: Spring Boot 3.4 REST controllers, Spring Security stateless JWT authentication/authorization, service-layer ownership isolation, DTOs, validation, Flyway migrations, JPA/Hibernate PostgreSQL persistence adapter, Micrometer/Actuator observability, and `StartupRecoveryService`.
- **`scheduler-ui`**: React 18 + TypeScript + Vite + Tailwind CSS + Recharts + Lucide dashboard (`http://localhost:5173`).
- **`deployment`** *(planned Phases 11–12)*: Docker, Docker Compose, Nginx, and GitHub Actions CI/CD.

```text
  scheduler-ui (React + TS + Vite)
        │  (Bearer JWT over CORS)
        ▼
  REST Client ──(Bearer JWT)──▶ SecurityFilterChain (Stateless JWT + CORS)
                                      │
                                      ▼
                               scheduler-api (Auth, Ownership Service, DTOs, Validation)
                                      │
                                      ├──▶ scheduler-core (Pure Java 21 Engine, DAG, PriorityQueue, WorkerPool)
                                      │          ▲ (JobPersistencePort)
                                      └──▶ JpaJobPersistenceAdapter + PostgresJobRepository + StartupRecoveryService
                                                 │
                                                 ▼
                                           PostgreSQL (Flyway V1 + V2 migrations)
```

## Completed Phases

### Phase 1: Core Java Job Model and Lifecycle
- **Value Object (`JobId`)**: Strongly typed UUID wrapper preventing ID mix-ups.
- **Lifecycle States (`JobStatus`)**: `CREATED`, `WAITING`, `READY`, `RUNNING`, `COMPLETED`, `FAILED`, `CANCELLED`.
- **State Machine (`JobStateMachine`)**: `EnumMap`/`EnumSet`-backed O(1) transition table enforcing legal transitions and rejecting mutations out of terminal states (`COMPLETED`, `CANCELLED`).
- **Thread-Safe Domain Entity (`Job`)**:
  - Fluent `Job.Builder` enforcing invariants (priority `1..10`, non-negative estimated duration, strictly positive timeout, deadline >= scheduledAt, no self-dependencies).
  - Internal `ReentrantLock` guarding mutable lifecycle state, atomic `tryStart` claiming (preventing duplicate concurrent execution), readiness evaluation (`promoteToReady` requiring `CREATED`/`WAITING`, `!now.isBefore(scheduledAt)`, and completed dependencies), automatic/manual retry transitions, cancellation, and consistent point-in-time `JobSnapshot`s.
  - Immutable `JobTransition` audit history on every state change.

### Phase 2: Scheduling Policies and Priority Queues
- **Interchangeable Strategy (`SchedulingPolicy`)**: Pure policy contract decoupling ordering logic from queue mechanics.
- **Policies Implemented**:
  - `FcfsSchedulingPolicy`: Earliest `submittedAt` first with `JobId` tie-breaker.
  - `SjfSchedulingPolicy`: Shortest `estimatedDuration` first with FCFS + `JobId` tie-breakers.
  - `PrioritySchedulingPolicy`: Highest `priority` (`10..1`) first with FCFS + `JobId` tie-breakers.
  - `HybridSchedulingPolicy`: Composite scoring over base priority, linear aging (anti-starvation), bounded deadline urgency (`HybridPolicyConfig`), and deterministic submission-time + `JobId` tie-breakers.
- **Thread-Safe Queue (`ReadyJobQueue`)**:
  - Combines `PriorityQueue<Job>` (O(log n) dispatch) with `HashMap<JobId, Job>` (O(1) duplicate prevention & lookup), guarded by `ReentrantLock`.
  - Automatically re-heapifies against a frozen evaluation timestamp for time-dependent policies without corrupting binary heap invariants.
  - Supports runtime policy switching (`switchPolicy`), lazy eviction of externally cancelled jobs, and ordered `snapshot()` views for monitoring.

### Phase 3: Dependency Graph and Cycle Detection
- **Directed Acyclic Graph (`DependencyGraph`)**:
  - Dual adjacency maps (`prerequisitesByJob` and `dependentsByJob`) for O(deg) prerequisite checks and downstream release.
  - Iterative 3-color DFS (`UNVISITED` / `VISITING` / `VISITED`) cycle detection returning exact cycle paths (`CyclicDependencyException`) without recursion stack-overflow risk on deep chains.
  - Deterministic Kahn's topological sort (`topologicalSort()`) and transitive downstream traversal (`getTransitiveDependents`).
- **Thread-Safe Coordinator (`DependencyManager`)**:
  - Atomic single-job (`registerJob`) and batch (`registerBatch`) DAG admission with staged validation and full rollback on cycles or missing prerequisites.
  - Releases downstream dependents (`onJobCompleted`) only when **all** prerequisites are `COMPLETED` and `scheduledAt` has arrived.
  - Configurable failure propagation via `DependencyFailurePolicy` (`FAIL_CASCADE`, `CANCEL_CASCADE`, `KEEP_WAITING`) and terminal cancellation propagation (`onJobCancelled`).

### Phase 4: Concurrent Worker Execution
- **Handler Abstraction (`JobHandler`, `JobHandlerRegistry`, `JobExecutionContext`)**: Decouples serializable job metadata from executable logic and passes cooperative cancellation flags (`throwIfCancelled()`).
- **Bounded Worker Pool (`WorkerPool`)**:
  - Fixed-size `ExecutorService` paired with an `ArrayBlockingQueue<WorkerSlot>` of worker permits (`worker-1..worker-N`) so jobs stay in `ReadyJobQueue` until a worker thread is free.
  - Prevents duplicate execution via `Job.tryStart()`, supports active cancellation (cooperative flag + `Future.cancel(true)` / thread interrupt), handles worker exceptions safely, and exposes real-time `WorkerSnapshot` availability & counters.
- **Orchestrator (`JobExecutionEngine`)**:
  - Event-driven `scheduler-dispatcher` thread waking via `ReentrantLock`/`Condition` on submission, worker completion, or periodic schedule ticks.
  - Automatically releases downstream DAG dependents upon completion and cascades failures/cancellations.

### Phase 5: Retry, Timeout and Failure Recovery
- **Retry Policy (`RetryPolicy`, `ExponentialBackoffRetryPolicy`)**:
  - Distinguishes initial execution (`attemptNumber = 1, retry = false`) from retries (`attemptNumber >= 2, retry = true`).
  - Exponential delay `min(maxDelay, initialDelay * multiplier^(retryNumber - 1))` with optional symmetric bounded jitter (`jitterFactor` in `[0.0, 1.0]`) and overflow-safe clamping.
  - Effective retries are bounded by `min(job.maxRetries, policy.maxRetriesCap)`; exhausted retries transition the job to `FAILED`.
- **Failure Classification (`FailureClassifier`, `DefaultFailureClassifier`, `NonRetryableJobException`)**:
  - Distinguishes `RETRYABLE` failures (including `JobTimeoutException`) from `NON_RETRYABLE` exceptions by walking the cause chain with cycle protection.
  - User cancellations (`CANCELLED` / `CancellationException`) are never retried.
- **Execution Timeout & Attempt Fencing (`TimeoutScheduler`, `ScheduledExecutorTimeoutScheduler`)**:
  - Schedules a timeout callback for `job.timeout`; atomically arbitrates completion-vs-timeout races via `outcomeClaimed` CAS.
  - Requests cooperative cancellation (`JobExecutionContext.isCancellationRequested()`) and interrupts the executing worker thread (`Future.cancel(true)` / `Thread.interrupt()`).
  - Enforces monotonic `executionSequence` fencing on `Job` (`completeIfAttempt`, `failIfAttempt`, `scheduleAutomaticRetryIfAttempt`) so stale attempts can never overwrite newer attempts.
- **Observability (`JobExecutionAttempt`, `RetryDecision`)**:
  - Records immutable per-attempt history (`attemptNumber`, `retry`, `workerId`, `startedAt`, `finishedAt`, `outcomeStatus`, `timedOut`, `failureReason`, `retryDecision`, `nextRetryAt`) inside `Job` and `JobExecutionEngine.executionHistory(jobId)`.
- **Known Limitations (Java Timeout & Interruption)**:
  - Java thread interruption is strictly cooperative: if a `JobHandler` swallows `InterruptedException` or performs uninterruptible I/O or CPU loops without checking `JobExecutionContext`, the JVM cannot forcibly kill the thread (`Thread.stop` is unsupported).
  - To prevent concurrent duplicate execution of a timed-out job while an uncooperative handler is still winding down, `WorkerPool` keeps the `WorkerSlot` busy and retains the active-execution fence until the handler exits; permanently stuck uncooperative handlers will continue occupying their worker slot until process restart.

### Phase 6: Spring Boot REST API and CRUD (`scheduler-api`)
- **Modular Separation**: `scheduler-api` wires `scheduler-core` via `SchedulerEngineConfig` and `SchedulerProperties` (environment-variable configurable via `application.yml`).
- **DTOs & Bean Validation**: Immutable Java `record` DTOs (`CreateJobRequest`, `UpdateJobRequest`, `JobResponse`, `JobExecutionAttemptResponse`, `QueueSnapshotResponse`, `WorkersOverviewResponse`, `SchedulerMetricsResponse`, `SwitchPolicyRequest`, `ApiErrorResponse`). Domain entities are never exposed directly.
- **Endpoints Implemented**:
  - `POST /api/jobs` (`201 Created`), `GET /api/jobs` (optional `status` / `jobType` filters), `GET /api/jobs/{id}`, `PUT /api/jobs/{id}` (pending jobs only), `DELETE /api/jobs/{id}` (`204 No Content`, rejects `RUNNING` with `409`).
  - `POST /api/jobs/{id}/retry`, `POST /api/jobs/{id}/cancel`, `GET /api/jobs/{id}/executions`.
  - `GET /api/scheduler/queue`, `GET /api/scheduler/workers`, `GET /api/scheduler/metrics`, `PUT /api/scheduler/policy`.
- **Global Exception Handling (`GlobalExceptionHandler`)**: Maps validation errors (`400`), missing jobs (`404`), cyclic dependencies / illegal state transitions / active-job conflicts (`409`), and unexpected errors (`500`).
- **Persistence Boundary (`JobRepository`)**: Backed by `InMemoryJobRepository` when `scheduler.persistence.enabled=false`, and by PostgreSQL / JPA in Phase 7.

### Phase 7: PostgreSQL Persistence, Hibernate/JPA & Crash Recovery
- **Flyway Schema (`scheduler-api/src/main/resources/db/migration/V1__init_schema.sql`)**:
  - `jobs`: Stores configuration, lifecycle `status`, `retry_count`, `max_retries`, `timeout_ms`, `execution_sequence`, single-instance ownership metadata (`execution_owner`, `worker_id`, `lease_until`), `@Version` optimistic lock, and `deleted_at` for soft deletion.
  - `job_dependencies`: Composite PK `(job_id, prerequisite_id)` with self-loop check (`job_id <> prerequisite_id`) and `ON DELETE RESTRICT` so prerequisites with active dependents cannot be deleted silently.
  - `job_execution_attempts`: Per-attempt history with `UNIQUE (job_id, attempt_number)`, nullable `finished_at` while `RUNNING`, `timed_out`, `retry_decision`, and `next_retry_at`.
  - `job_transitions`: Append-only lifecycle transition log (`BIGSERIAL`), retained when jobs are soft-deleted.
  - `scheduler_config`: Persists active `scheduling_policy`, `HybridPolicyConfig` weights, `worker_count`, and `failure_policy`.
- **Domain Reconstitution (`Job.reconstitute` & `DependencyManager.restoreBatch`)**:
  - Restores persisted jobs, dependencies, transitions, and attempts in topological order without replaying `CREATED -> WAITING -> READY` transitions.
- **Durable Execution Claim & Atomic Outcomes (`JpaJobPersistenceAdapter`)**:
  - Claims `READY` jobs atomically via conditional SQL (`WHERE id = :id AND status = 'READY' AND deleted_at IS NULL`), incrementing `execution_sequence` and `version`, inserting the unfinished attempt row (`outcome_status = 'RUNNING'`) and `READY -> RUNNING` transition in a committed `REQUIRES_NEW` transaction *before* running `JobHandler`.
  - Database transactions are never held open while `JobHandler` executes.
  - Attempt outcomes (`COMPLETED`, `WAITING`, `FAILED`, `CANCELLED`) are fenced by `WHERE id = :id AND execution_sequence = :expectedSequence` and persisted atomically alongside downstream dependency updates.
- **Startup Crash Recovery (`StartupRecoveryService` + `SchedulerLifecycleCoordinator`)**:
  - Runs via `SmartLifecycle` before `JobExecutionEngine.start()` begins dispatching.
  - `COMPLETED` / `CANCELLED` / `FAILED`: restored without re-execution; cancellation/failure cascades are reconciled.
  - `CREATED` / `WAITING`: dependency edges and `scheduled_at` are restored; eligible jobs promote to `READY`.
  - `READY`: restored and enqueued into `ReadyJobQueue`.
  - `RUNNING` (orphaned by crash): locates the unfinished attempt, closes it as `INTERRUPTED` (`"Execution interrupted by application restart"`) without duplicating `attempt_number`, and either consumes one retry via `RetryPolicy` (`retry_count < max_retries` → `WAITING`) or marks `FAILED` (`max_retries = 0` or exhausted).
- **Delivery Semantics & Deployment Scope**:
  - **At-least-once delivery**: For retryable/recoverable jobs, if a process crashes after executing external side effects and before committing `COMPLETED`, recovery will re-execute the job. Handlers interacting with external systems should use stable idempotency keys.
  - **Single-instance scope**: Designed for a single scheduler application instance. `execution_owner`, `worker_id`, and `lease_until` are persisted for diagnostics and recovery; multi-instance distributed leader election / heartbeat lease stealing is intentionally out of scope for Phases 7–8.

### Phase 8: Scheduler Observability and Monitoring
- **Pure-Core Lifecycle Hook (`SchedulerMetricsListener`)**:
  - `scheduler-core` emits verified lifecycle events (`onJobSubmitted`, `onExecutionStarted`, `onAttemptFinished`, `onJobCompleted`, `onJobFailed`, `onJobCancelled`, `onRetryScheduled`, `onJobTimedOut`) and live counts (`readyQueueSize`, `waitingQueueSize`) with zero Spring, Actuator, or Micrometer dependencies.
- **Micrometer Instrumentation (`MicrometerSchedulerMetrics` & `SchedulerEngineConfig.schedulerStateMeterBinder`)**:
  - Binds low-cardinality `Counter`, `Gauge`, and `Timer` meters without high-cardinality `jobId` tags.
  - Only updates outcome counters after persistence commits succeed; failed DB claims and listener exceptions never leak worker slots or falsely inflate completion counts.
- **Spring Boot Actuator & Prometheus**:
  - Exposes `/actuator/health`, `/actuator/info`, `/actuator/metrics`, and `/actuator/prometheus`.
  - Sensitive operational endpoints (`/actuator/env`, `/actuator/configprops`, etc.) are not exposed; `management.endpoint.health.show-details` is `never` with `show-components: always` (`db` and custom `scheduler` health indicators).
- **Monitoring REST API (`/api/scheduler/monitoring`)**:
  - Backed strictly by live in-memory engine state and Micrometer counters/timers so frequent monitoring polls incur zero database queries.
  - Clearly distinguishes cumulative counters/timers from point-in-time queue and worker gauges.
- **Structured Logging**:
  - Emits structured key-value log fields (`jobId`, `attemptNumber`, `executionSequence`, `workerId`, `jobStatus`, `executionDuration`, `failureReason`) across submission, claim, execution start/complete/fail/timeout/cancel, retry scheduling, and crash recovery while never logging payloads or credentials.

## Metrics Reference

| Micrometer Name | Type | Prometheus Name | Semantics |
|---|---|---|---|
| `scheduler.jobs.submitted` | Counter | `scheduler_jobs_submitted_total` | Cumulative jobs accepted by `JobExecutionEngine` |
| `scheduler.jobs.completed` | Counter | `scheduler_jobs_completed_total` | Cumulative jobs reaching terminal `COMPLETED` |
| `scheduler.jobs.failed` | Counter | `scheduler_jobs_failed_total` | Cumulative jobs reaching terminal `FAILED` |
| `scheduler.jobs.cancelled` | Counter | `scheduler_jobs_cancelled_total` | Cumulative cancelled jobs (including cascades) |
| `scheduler.jobs.retried` | Counter | `scheduler_jobs_retried_total` | Cumulative automatic + manual retry schedules |
| `scheduler.jobs.timed_out` | Counter | `scheduler_jobs_timed_out_total` | Cumulative worker attempt timeouts |
| `scheduler.queue.ready.size` | Gauge | `scheduler_queue_ready_size` | Current `READY` priority queue size |
| `scheduler.queue.waiting.size` | Gauge | `scheduler_queue_waiting_size` | Current `WAITING` jobs (schedule/backoff/DAG) |
| `scheduler.workers.active` | Gauge | `scheduler_workers_active` | Currently busy worker threads |
| `scheduler.workers.available` | Gauge | `scheduler_workers_available` | Currently idle worker slots |
| `scheduler.workers.total` | Gauge | `scheduler_workers` | Fixed configured worker pool capacity |
| `scheduler.job.execution.duration` | Timer | `scheduler_job_execution_duration_seconds_*` | Attempt execution duration |
| `scheduler.job.queue.wait.duration` | Timer | `scheduler_job_queue_wait_duration_seconds_*` | Queue wait from `max(submittedAt, scheduledAt)` to claim |

## Monitoring REST API & Actuator

| Endpoint | Purpose |
|---|---|
| `GET /api/scheduler/monitoring/summary` | Combined cumulative job counters + current engine/queue/worker state |
| `GET /api/scheduler/monitoring/workers` | Worker pool capacity, utilization, and per-slot snapshots |
| `GET /api/scheduler/monitoring/queue` | Live `readyQueueSize`, `waitingQueueSize`, and ordered `READY` job DTOs |
| `GET /api/scheduler/monitoring/metrics` | Detailed cumulative counters/timers + point-in-time queue/worker snapshot |
| `GET /actuator/health` | Aggregate health (`UP`/`DOWN`) with `db` and `scheduler` component status |
| `GET /actuator/info` | Non-sensitive application metadata & deployment scope |
| `GET /actuator/metrics` | Micrometer metric catalog and inspection |
| `GET /actuator/prometheus` | Prometheus text exposition scrape endpoint |

Example `GET /api/scheduler/monitoring/summary` response:

```json
{
  "capturedAt": "2026-12-12T12:50:30Z",
  "activePolicy": "HYBRID",
  "engineRunning": true,
  "cumulative": {
    "submittedJobs": 12,
    "completedJobs": 9,
    "failedJobs": 1,
    "cancelledJobs": 1,
    "retriedJobs": 2,
    "timedOutJobs": 1
  },
  "current": {
    "readyQueueSize": 0,
    "waitingQueueSize": 0,
    "activeWorkers": 1,
    "availableWorkers": 3,
    "totalWorkers": 4,
    "workerUtilization": 0.25
  }
}
```

Example Prometheus `prometheus.yml` scrape configuration:

```yaml
scrape_configs:
  - job_name: "job-scheduler-api"
    metrics_path: "/actuator/prometheus"
    scrape_interval: 15s
    static_configs:
      - targets: ["localhost:8080"]
```

### Phase 10: React Frontend Dashboard (`scheduler-ui`)
- **Frontend Architecture**:
  - `src/config/env.ts` & `.env.example`: configures backend API origin via `VITE_API_BASE_URL` (default `http://localhost:8080`, matching `scheduler-api` CORS defaults).
  - `src/types/`: strict TypeScript contracts (`auth.ts`, `job.ts`, `monitoring.ts`, `api.ts`) mapped directly to `scheduler-api` DTOs (`JobResponse`, `CreateJobRequest`, `JobExecutionAttemptResponse`, `MonitoringSummaryResponse`, `WorkersOverviewResponse`, `MonitoringQueueResponse`, `MonitoringMetricsResponse`, `ApiErrorResponse`).
  - `src/services/`: centralized Axios client (`httpClient.ts`) with Bearer JWT injection, `ApiClientError` error normalization, global `401` session expiration listener (excluding `/api/auth/login` and `/api/auth/register`), `authStorage.ts` (persists JWT metadata without passwords and discards expired sessions), `authService.ts`, `jobService.ts`, and `monitoringService.ts`.
  - `src/context/AuthContext.tsx` & `src/components/ProtectedRoute.tsx`: manages reactive session state, logout clearing, and role-aware route/navigation gating (`ROLE_USER` vs `ROLE_ADMIN`) while keeping the backend as the security authority.
  - **Pages**:
    - `/login`, `/register`: stateless JWT login and `ROLE_USER` registration.
    - `/dashboard`: real database-aggregated counts via `GET /api/jobs/summary` (`totalJobs` + `CREATED`/`WAITING`/`READY`/`RUNNING`/`COMPLETED`/`FAILED`/`CANCELLED`), Recharts status distribution bar chart, and recent jobs slice (`GET /api/jobs/paged?page=0&size=8`).
    - `/jobs`, `/jobs/new`, `/jobs/:id`: filterable (`status`, `jobType`) and paginated (`GET /api/jobs/paged` envelope with `totalElements`, `totalPages`, `first`, `last`) job listing, job creation form, retry trigger for failed jobs, confirmation dialogs before destructive cancel/delete actions, safe `lastError`/payload rendering, and execution attempt history table.
    - `/monitoring` & `/admin` (`ROLE_ADMIN` only): worker utilization cards & per-worker snapshot table (`IDLE`/`BUSY`), ready/waiting queue depth & ordered `ReadyJobQueue` preview, cumulative Micrometer counters, execution/queue-wait duration cards, `/actuator/prometheus` scrape inspector, `/actuator/health` component status, system-wide job visibility (including ownerless legacy jobs), and runtime scheduling policy switcher (`PUT /api/scheduler/policy`).

#### Dashboard Summary & Pagination Contracts (`Phase 10.1`)

- **`GET /api/jobs/summary`** (`JobSummaryResponse`):
  - Aggregates active (`deleted_at IS NULL`) jobs by status in PostgreSQL (`GROUP BY j.status`) without loading jobs into Java heap: `{ totalJobs, created, waiting, ready, running, completed, failed, cancelled }`.
  - `ROLE_USER` receives strictly owner-scoped counts (`owner_id = callerId`). `ROLE_ADMIN` receives system-wide counts including legacy ownerless (`owner_id IS NULL`) jobs.
- **`GET /api/jobs/paged`** (`PagedResponse<JobResponse>`):
  - Supports `status`, `jobType`, `page` (default `0`, `>= 0`), and `size` (default `10`, `1..100`) with deterministic `ORDER BY submitted_at DESC, id ASC` sorting and batch hydration (no N+1 queries).
  - Returns `{ content, page, size, totalElements, totalPages, first, last }`.
  - Preserves legacy `GET /api/jobs` (plain `JobResponse[]` JSON array) for backwards compatibility.

#### Frontend Bundle & Code Splitting (`Phase 10.1`)

Routes in `src/App.tsx` use `React.lazy(...)` with `<Suspense>` fallbacks, and `vite.config.ts` separates heavy dependencies via `manualChunks`:
- **Before (Phase 10 single bundle)**: `index-*.js` **`721.01 kB`** (`gzip: 209.63 kB`).
- **After (Phase 10.1 split build)**: entry `index-*.js` **`75.78 kB`** (`gzip: 27.95 kB`), `vendor-react-*.js` **`181.62 kB`** (`gzip: 59.84 kB`), `vendor-charts-*.js` (**Recharts**, loaded only on `/dashboard` and `/monitoring`) **`395.85 kB`** (`gzip: 108.85 kB`), `vendor-icons-*.js` **`13.82 kB`**, plus lazy route chunks (`3.07 kB`–`10.10 kB`), with zero chunks over 500 kB.

#### JWT Storage Security Review

- **Current storage (`authStorage.ts` / `httpClient.ts` / `AuthContext.tsx`)**: Access JWT metadata (`accessToken`, `expiresAt`, `userId`, `email`, `role` — never passwords) is persisted in `window.localStorage`.
- **Risk assessment (NOT XSS-proof)**: Because `localStorage` is readable by JavaScript running in the origin, any cross-site scripting (XSS) vulnerability would expose the Bearer JWT for exfiltration. Keep strict CSP, avoid unsafe HTML injection, and never log tokens.
- **Expiration & revocation**: `AuthContext` schedules proactive logout at `expiresAt`, and `JwtService.verifyAndParse` enforces signature and `exp` server-side on every request. No refresh tokens are issued (`JWT_EXPIRATION_MS`, default 1 hour). Logout clears `localStorage` client-side, and `JwtAuthenticationFilter` trusts stateless JWT claims without a per-request DB check or server-side blocklist — therefore an already-issued token for a disabled account (`enabled=false`) remains valid until `exp` unless server-side revocation is added.
- **Migrating to `HttpOnly; Secure; SameSite` cookies (future consideration)**: Would require `AuthController` to set `Set-Cookie: HttpOnly; Secure; SameSite=Lax/Strict`, `JwtAuthenticationFilter` to read the auth cookie, re-enabling CSRF protection (e.g. `CookieCsrfTokenRepository`), setting `CorsConfiguration.setAllowCredentials(true)` + Axios `withCredentials: true`, and adding server-side session/token revocation or DB `enabled` checks.

#### Running Backend + Frontend Locally

1. **Install artifacts locally & start the Spring Boot backend (`scheduler-api`)**:
   ```bash
   # Ensure PostgreSQL is running and environment variables (DB_URL, DB_USERNAME, DB_PASSWORD, JWT_SECRET, etc.) are exported
   mvn -DskipTests install
   mvn -pl scheduler-api spring-boot:run
   ```
2. **Configure and start the React frontend (`scheduler-ui`)**:
   ```bash
   cd scheduler-ui
   cp .env.example .env   # sets VITE_API_BASE_URL=http://localhost:8080
   npm install
   npm run dev
   ```
   Open `http://localhost:5173`, register/sign in on `/login`, and navigate between User Dashboard, Jobs, and (when authenticated as `ROLE_ADMIN`) Monitoring and Admin Console.

#### Capturing Dashboard Screenshots

With both servers running on `http://localhost:8080` and `http://localhost:5173`:
1. Sign in as a `ROLE_USER` account, submit a few jobs on `/jobs/new`, and capture `/dashboard` and `/jobs/:id` (showing attempt history).
2. Sign in as a `ROLE_ADMIN` account (provisioned via `SCHEDULER_BOOTSTRAP_ADMIN_EMAIL` / `SCHEDULER_BOOTSTRAP_ADMIN_PASSWORD`) and capture `/monitoring` (worker utilization, queue sizes, counters, `/actuator/prometheus` view) and `/admin` (policy switcher + legacy ownerless jobs).

#### Verification & Playwright E2E (`scheduler-ui`)

```bash
cd scheduler-ui
npm test                       # runs Vitest unit and React Testing Library suites
npm run build                  # runs TypeScript check (tsc -b) and Vite code-split bundle (dist/)
npx playwright install chromium
```

To run real-browser Playwright E2E tests (`e2e/scheduler.spec.ts`) against a running `scheduler-api` (backed by a dedicated PostgreSQL test database such as `job_scheduler_test`) and running frontend dev/preview server:

```bash
# Terminal 1: Start scheduler-api against test PostgreSQL DB with a provisioned E2E admin account
export DB_URL=jdbc:postgresql://localhost:5432/job_scheduler_test
export DB_USERNAME=<your_db_user>
export DB_PASSWORD=<your_db_password>
export JWT_SECRET=<at-least-32-byte-random-secret>
export SCHEDULER_BOOTSTRAP_ADMIN_EMAIL=<e2e-admin-email>
export SCHEDULER_BOOTSTRAP_ADMIN_PASSWORD=<strong-e2e-admin-password>
mvn -pl scheduler-api spring-boot:run

# Terminal 2: Start Vite UI and run Playwright
cd scheduler-ui
npm run dev
export E2E_BASE_URL=http://localhost:5173
export E2E_API_URL=http://localhost:8080
export E2E_ADMIN_EMAIL=<e2e-admin-email>
export E2E_ADMIN_PASSWORD=<strong-e2e-admin-password>
npm run test:e2e
```

### Phase 9: Authentication, Authorization and Job Ownership
- **Stateless JWT Security (`JwtService`, `JwtAuthenticationFilter`, `SecurityConfig`)**:
  - Uses Spring Security with `SessionCreationPolicy.STATELESS`, CSRF disabled for Bearer-token APIs, strict HS256 (`HmacSHA256`) JWT signing and constant-time verification (`MessageDigest.isEqual`), `alg=HS256`/`typ=JWT`/issuer/expiration validation, and JSON `401`/`403` error handlers.
  - Signing secret is supplied exclusively via `JWT_SECRET` (validated fail-fast at startup for presence, non-placeholder value, and `>= 32` byte length). Tokens and passwords are never logged.
  - Explicit origin-based CORS (`SCHEDULER_CORS_ALLOWED_ORIGINS`); wildcard `*` origins are rejected at startup.
- **User & Role Model (`V2__users_and_job_ownership.sql`)**:
  - Adds `users` table (`id UUID PK`, `email VARCHAR(320) UNIQUE`, `password_hash`, `role IN ('ROLE_USER','ROLE_ADMIN')`, `enabled`, `created_at`, `updated_at`) and nullable `jobs.owner_id` FK (`REFERENCES users(id) ON DELETE RESTRICT`, indexed for active jobs).
  - Existing ownerless rows (`owner_id IS NULL`) and prior execution/transition audit records are preserved unmodified during migration.
- **Authentication & Provisioning (`AuthService`, `AuthController`, `AdminBootstrapRunner`)**:
  - `POST /api/auth/register`: trims/lowercases email, validates password complexity (8–128 chars with upper, lower, and digit), BCrypt-hashes password, enforces uniqueness (`409 Conflict`), and hardcodes `ROLE_USER` (ignoring any role supplied by public callers).
  - `POST /api/auth/login`: verifies BCrypt hash with timing-equalized failure handling and returns identical `401 Unauthorized` (`"Invalid credentials"`) without leaking account existence.
  - Administrator accounts have no public registration path and no hardcoded default credentials; explicit `SCHEDULER_BOOTSTRAP_ADMIN_EMAIL` + `SCHEDULER_BOOTSTRAP_ADMIN_PASSWORD` provisions a new `ROLE_ADMIN` without ever promoting existing `ROLE_USER` accounts.
- **Job Ownership & IDOR Prevention (`JobSchedulerService`, `PostgresJobRepository`, `InMemoryJobRepository`)**:
  - Ownership is enforced inside service and repository queries (`findByIdForOwner`, `findAllForOwner`, `areAllOwnedBy`):
    - `ROLE_USER`: can create own jobs and list/read/update/delete/retry/cancel/view attempts **only** for owned jobs. Cross-user job operations and legacy ownerless jobs return uniform `404 Not Found` (avoiding UUID existence oracles); cross-user dependency references fail with a uniform dependency error.
    - `ROLE_ADMIN`: can manage all jobs (including legacy ownerless jobs), `/api/scheduler/**`, `/api/scheduler/monitoring/**`, `/actuator/info`, `/actuator/metrics/**`, and `/actuator/prometheus`.
    - `GET /actuator/health` remains public with minimal non-sensitive status (`show-details: never`).

#### Authentication & Role Matrix

| Route | Anonymous | `ROLE_USER` | `ROLE_ADMIN` |
|---|---|---|---|
| `POST /api/auth/register`, `POST /api/auth/login` | Allowed | Allowed | Allowed |
| `GET /actuator/health` | Allowed (status only) | Allowed (status only) | Allowed (status only) |
| `/api/jobs/**` | `401` | Own jobs only (`404` otherwise) | All jobs (including legacy) |
| `/api/scheduler/**`, `/api/scheduler/monitoring/**` | `401` | `403` | Allowed |
| `/actuator/info`, `/actuator/metrics/**`, `/actuator/prometheus` | `401` | `403` | Allowed |

#### Registration & Login Examples

```bash
# Register (always assigns ROLE_USER)
curl -X POST http://localhost:8080/api/auth/register \
  -H "Content-Type: application/json" \
  -d '{"email":"operator@example.com","password":"<your-strong-password>"}'

# Login to obtain Bearer JWT
curl -X POST http://localhost:8080/api/auth/login \
  -H "Content-Type: application/json" \
  -d '{"email":"operator@example.com","password":"<your-strong-password>"}'

# Submit a job as the authenticated user
curl -X POST http://localhost:8080/api/jobs \
  -H "Authorization: Bearer <jwt-token>" \
  -H "Content-Type: application/json" \
  -d '{"name":"sample-job","jobType":"NOOP"}'
```

## Configuration (Environment Variables)

Never commit database credentials, JWT secrets, or admin passwords. Configure via environment variables:

```bash
export DB_URL=jdbc:postgresql://localhost:5432/job_scheduler
export DB_USERNAME=<your_db_user>
export DB_PASSWORD=<your_db_password>
export SCHEDULER_PERSISTENCE_ENABLED=true

# Phase 9 JWT & Security
export JWT_SECRET=<at-least-32-byte-random-secret>
export JWT_EXPIRATION_MS=3600000
export JWT_ISSUER=job-scheduler-api
export SCHEDULER_CORS_ALLOWED_ORIGINS=http://localhost:3000,http://localhost:5173

# Optional initial admin bootstrap (creates only if email does not exist; never auto-promotes)
export SCHEDULER_BOOTSTRAP_ADMIN_EMAIL=<admin-email>
export SCHEDULER_BOOTSTRAP_ADMIN_PASSWORD=<strong-admin-password>
```

Latest verified backend suite (`mvn test` with PostgreSQL 18.7): **144 tests run, 144 passed, 0 failures, 0 skipped** (`scheduler-core`: 117, `scheduler-api`: 27 including 10 live PostgreSQL integration tests).
Latest verified frontend suite (`npm test` in `scheduler-ui`): **16 tests run, 16 passed, 0 failures** across 4 Vitest suites, plus clean code-split production build (`npm run build`) and **1 Playwright Chromium E2E test passed** covering all 13 live browser scenarios against running `scheduler-api` + PostgreSQL 18.7.

## Verification

Run the unit and non-DB API tests from `job-scheduler`:

```bash
mvn test
```

Run the real PostgreSQL + Flyway + Crash Recovery integration tests (`PostgresPersistenceIntegrationTest`, `PostgresCrashRecoveryIntegrationTest`):
1. **With Docker running (Testcontainers `postgres:16-alpine`)**:
   ```bash
   mvn test
   ```
2. **Without Docker, using a local PostgreSQL instance**:
   Create an empty database (e.g., `job_scheduler_test`) and export:
   ```bash
   export TEST_DB_URL=jdbc:postgresql://localhost:5432/job_scheduler_test
   export TEST_DB_USERNAME=<your_db_user>
   export TEST_DB_PASSWORD=<your_db_password>
   mvn test
   ```

To run the REST API locally against PostgreSQL:

```bash
mvn -pl scheduler-api spring-boot:run
```

Inspect live monitoring endpoints while running:

```bash
curl http://localhost:8080/api/scheduler/monitoring/summary
curl http://localhost:8080/actuator/health
curl http://localhost:8080/actuator/prometheus
```

