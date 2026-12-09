package com.scheduler.core.execution;

import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobExecutionAttempt;

import java.time.Instant;
import java.util.List;

/**
 * Pure-Java persistence port invoked by {@link WorkerPool} and {@link JobExecutionEngine}
 * to durably claim execution, record atomic outcomes, and persist promoted waiting jobs
 * without introducing Spring or JPA dependencies into {@code scheduler-core}.
 */
public interface JobPersistencePort {

    JobPersistencePort NO_OP = new JobPersistencePort() {
        @Override
        public boolean tryClaimExecution(Job job, String workerId, int attemptNumber, Instant startedAt) {
            return true;
        }

        @Override
        public void recordExecutionOutcome(Job job, JobExecutionAttempt attempt, List<Job> dependencyAffectedJobs) {
        }

        @Override
        public void persistPromotedJobs(List<Job> promotedJobs) {
        }

        @Override
        public void persistCancellation(Job cancelledJob, List<Job> cascadeCancelled) {
        }
    };

    /**
     * Atomically claims a {@code READY} job in durable storage and creates its unfinished
     * execution-attempt row and transition record before any {@link JobHandler} runs.
     *
     * @return {@code true} if the durable claim succeeded and committed.
     */
    boolean tryClaimExecution(Job job, String workerId, int attemptNumber, Instant startedAt);

    /**
     * Atomically persists the attempt outcome, updated job status/retry metadata, transition
     * record, and any downstream dependency state changes triggered by the outcome.
     */
    void recordExecutionOutcome(Job job, JobExecutionAttempt attempt, List<Job> dependencyAffectedJobs);

    /**
     * Reconciles a durable {@code RUNNING} claim when the local in-memory job could not
     * transition to {@code RUNNING} immediately after the claim committed.
     */
    default void abortClaimedExecution(
            Job job,
            int attemptNumber,
            Instant startedAt,
            Instant abortedAt,
            String reason
    ) {
    }

    /**
     * Persists jobs promoted from {@code WAITING} to {@code READY} when their schedule arrives.
     */
    void persistPromotedJobs(List<Job> promotedJobs);

    /**
     * Persists a job cancellation and any cascade-cancelled downstream dependents.
     */
    void persistCancellation(Job cancelledJob, List<Job> cascadeCancelled);

    /**
     * Persists downstream jobs whose status changed during dependency failure/cancellation reconciliation.
     */
    default void persistDependencyEffects(List<Job> affectedDependents) {
    }
}
