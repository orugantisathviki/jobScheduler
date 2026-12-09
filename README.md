# Intelligent Job Scheduling and Execution Engine

A production-inspired, modular monolithic background job scheduling platform built in Java 21, inspired by Operating System scheduling algorithms.

## Architecture Overview

The project is organized into decoupled modules so the core scheduling engine remains completely independent of Spring Boot, JPA, and web frameworks:

- **`scheduler-core`**: Pure Java 21 domain model (`Job.reconstitute`), lifecycle state machine, scheduling policies, dependency DAG, worker pool, execution engine, retry manager, and framework-agnostic `JobPersistencePort`.
- **`scheduler-api`**: Spring Boot 3.4 REST controllers, service layer, DTOs, validation, Flyway migrations, JPA/Hibernate PostgreSQL persistence adapter, and `StartupRecoveryService`.
- **`scheduler-ui`** *(planned Phase 9)*: React + Tailwind CSS + Recharts monitoring dashboard.
- **`security`** *(planned Phase 8)*: Authentication and role-based authorization boundaries.
- **`deployment`** *(planned Phases 11–12)*: Docker, Docker Compose, Nginx, and GitHub Actions CI/CD.

```text
  REST Client ──▶ scheduler-api (Controllers, DTOs, Validation, @Transactional)
                        │
                        ├──▶ scheduler-core (Pure Java 21 Engine, DAG, PriorityQueue, WorkerPool)
                        │          ▲ (JobPersistencePort)
                        └──▶ JpaJobPersistenceAdapter + PostgresJobRepository + StartupRecoveryService
                                   │
                                   ▼
                             PostgreSQL (Flyway V1__init_schema.sql)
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
  - **Single-instance scope**: Designed for a single scheduler application instance. `execution_owner`, `worker_id`, and `lease_until` are persisted for diagnostics and recovery; multi-instance distributed leader election / heartbeat lease stealing is intentionally out of scope for Phase 7.

## Configuration (Environment Variables)

Never commit database credentials. Configure PostgreSQL via environment variables:

```bash
export DB_URL=jdbc:postgresql://localhost:5432/job_scheduler
export DB_USERNAME=<your_db_user>
export DB_PASSWORD=<your_db_password>
export SCHEDULER_PERSISTENCE_ENABLED=true
```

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

