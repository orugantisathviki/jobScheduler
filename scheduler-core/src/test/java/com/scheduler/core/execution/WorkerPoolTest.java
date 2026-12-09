package com.scheduler.core.execution;

import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobStatus;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class WorkerPoolTest {

    private Job newReadyJob(String name) {
        Instant now = Instant.now();
        Job job = Job.builder(name, "TEST").submittedAt(now).build();
        job.promoteToReady(now, true, "Ready");
        return job;
    }

    @Test
    void shouldEnforceBoundedConcurrencyAndReuseFixedThreads() throws Exception {
        try (WorkerPool pool = new WorkerPool(3)) {
            AtomicInteger concurrent = new AtomicInteger();
            AtomicInteger maxConcurrent = new AtomicInteger();
            Set<String> threadNames = Collections.synchronizedSet(new HashSet<>());
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch firstWaveStarted = new CountDownLatch(3);

            List<CompletableFuture<JobExecutionResult>> futures = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                Job job = newReadyJob("job-" + i);
                WorkerPool.WorkerSlot slot = null;
                while (slot == null) {
                    slot = pool.tryAcquireSlot().orElse(null);
                    if (slot == null) {
                        Thread.sleep(5);
                    }
                }
                Optional<CompletableFuture<JobExecutionResult>> dispatched = pool.tryDispatch(
                        job,
                        slot,
                        ctx -> {
                            threadNames.add(Thread.currentThread().getName());
                            int cur = concurrent.incrementAndGet();
                            maxConcurrent.accumulateAndGet(cur, Math::max);
                            firstWaveStarted.countDown();
                            release.await(5, TimeUnit.SECONDS);
                            concurrent.decrementAndGet();
                        },
                        result -> {
                        }
                );
                assertThat(dispatched).isPresent();
                futures.add(dispatched.get());
                if (i == 2) {
                    assertThat(firstWaveStarted.await(2, TimeUnit.SECONDS)).isTrue();
                    assertThat(pool.activeWorkerCount()).isEqualTo(3);
                    assertThat(pool.availableWorkerCount()).isEqualTo(0);
                    assertThat(pool.snapshots()).allSatisfy(s -> assertThat(s.state()).isEqualTo(WorkerState.BUSY));
                    release.countDown();
                }
            }

            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).get(5, TimeUnit.SECONDS);
            assertThat(maxConcurrent.get()).isLessThanOrEqualTo(3);
            assertThat(threadNames).hasSizeLessThanOrEqualTo(3);
            assertThat(pool.availableWorkerCount()).isEqualTo(3);
            assertThat(pool.activeWorkerCount()).isZero();
        }
    }

    @Test
    void shouldPreventDuplicateConcurrentExecutionOfSameJob() throws Exception {
        try (WorkerPool pool = new WorkerPool(2)) {
            Job job = newReadyJob("single-run");
            AtomicInteger executions = new AtomicInteger();
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);

            WorkerPool.WorkerSlot slot1 = pool.tryAcquireSlot().orElseThrow();
            Optional<CompletableFuture<JobExecutionResult>> first = pool.tryDispatch(
                    job,
                    slot1,
                    ctx -> {
                        executions.incrementAndGet();
                        started.countDown();
                        release.await(2, TimeUnit.SECONDS);
                    },
                    r -> {
                    }
            );
            assertThat(first).isPresent();
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();

            WorkerPool.WorkerSlot slot2 = pool.tryAcquireSlot().orElseThrow();
            Optional<CompletableFuture<JobExecutionResult>> duplicate = pool.tryDispatch(
                    job,
                    slot2,
                    ctx -> executions.incrementAndGet(),
                    r -> {
                    }
            );
            assertThat(duplicate).isEmpty();
            // Slot2 must be returned cleanly when dispatch rejects duplicate
            assertThat(pool.availableWorkerCount()).isEqualTo(1);

            release.countDown();
            first.get().get(2, TimeUnit.SECONDS);
            assertThat(executions.get()).isEqualTo(1);
        }
    }

    @Test
    void shouldHandleHandlerExceptionsAndRecoverWorkerSlot() throws Exception {
        try (WorkerPool pool = new WorkerPool(1)) {
            Job failing = newReadyJob("boom");
            WorkerPool.WorkerSlot slot = pool.tryAcquireSlot().orElseThrow();

            CompletableFuture<JobExecutionResult> future = pool.tryDispatch(
                    failing,
                    slot,
                    ctx -> {
                        throw new IllegalStateException("Simulated failure");
                    },
                    r -> {
                    }
            ).orElseThrow();

            JobExecutionResult result = future.get(2, TimeUnit.SECONDS);
            assertThat(result.finalAttemptStatus()).isEqualTo(JobStatus.FAILED);
            assertThat(result.errorMessage()).contains("Simulated failure");
            assertThat(failing.getStatus()).isEqualTo(JobStatus.FAILED);
            assertThat(pool.availableWorkerCount()).isEqualTo(1);
            assertThat(pool.snapshots().getFirst().failedCount()).isEqualTo(1);
        }
    }

    @Test
    void shouldInterruptAndCancelRunningJob() throws Exception {
        try (WorkerPool pool = new WorkerPool(1)) {
            Job longJob = newReadyJob("cancellable");
            CountDownLatch started = new CountDownLatch(1);
            WorkerPool.WorkerSlot slot = pool.tryAcquireSlot().orElseThrow();

            CompletableFuture<JobExecutionResult> future = pool.tryDispatch(
                    longJob,
                    slot,
                    ctx -> {
                        started.countDown();
                        while (true) {
                            ctx.throwIfCancelled();
                            Thread.sleep(20);
                        }
                    },
                    r -> {
                    }
            ).orElseThrow();

            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            longJob.tryCancel(Instant.now(), "User requested cancel");
            assertThat(pool.cancelIfRunning(longJob.getId())).isTrue();

            JobExecutionResult result = future.get(2, TimeUnit.SECONDS);
            assertThat(result.finalAttemptStatus()).isEqualTo(JobStatus.CANCELLED);
            assertThat(longJob.getStatus()).isEqualTo(JobStatus.CANCELLED);
            assertThat(pool.availableWorkerCount()).isEqualTo(1);
            assertThat(pool.shutdownAndAwait(Duration.ofSeconds(2))).isTrue();
        }
    }
}
