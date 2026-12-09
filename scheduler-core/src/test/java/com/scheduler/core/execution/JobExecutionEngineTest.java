package com.scheduler.core.execution;

import com.scheduler.core.dependency.DependencyFailurePolicy;
import com.scheduler.core.dependency.DependencyManager;
import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobStatus;
import com.scheduler.core.policy.FcfsSchedulingPolicy;
import com.scheduler.core.policy.PrioritySchedulingPolicy;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class JobExecutionEngineTest {

    @Test
    void shouldExecuteDiamondDagConcurrentlyInValidOrder() throws Exception {
        JobHandlerRegistry registry = new JobHandlerRegistry();
        List<String> completionOrder = Collections.synchronizedList(new ArrayList<>());

        registry.register("STEP", ctx -> {
            Thread.sleep(25);
            completionOrder.add(ctx.jobName());
        });

        try (JobExecutionEngine engine = new JobExecutionEngine(new FcfsSchedulingPolicy(), 2, registry)) {
            engine.start();

            Instant now = Instant.now();
            Job a = Job.builder("A", "STEP").submittedAt(now).build();
            Job b = Job.builder("B", "STEP").submittedAt(now).addDependency(a.getId()).build();
            Job c = Job.builder("C", "STEP").submittedAt(now).addDependency(a.getId()).build();
            Job d = Job.builder("D", "STEP").submittedAt(now)
                    .addDependency(b.getId())
                    .addDependency(c.getId())
                    .build();

            List<CompletableFuture<JobExecutionResult>> futures = engine.submitBatch(List.of(d, c, b, a));
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).get(5, TimeUnit.SECONDS);

            assertThat(completionOrder).hasSize(4);
            assertThat(completionOrder.getFirst()).isEqualTo("A");
            assertThat(completionOrder.getLast()).isEqualTo("D");
            assertThat(a.getStatus()).isEqualTo(JobStatus.COMPLETED);
            assertThat(b.getStatus()).isEqualTo(JobStatus.COMPLETED);
            assertThat(c.getStatus()).isEqualTo(JobStatus.COMPLETED);
            assertThat(d.getStatus()).isEqualTo(JobStatus.COMPLETED);
        }
    }

    @Test
    void shouldPreservePriorityOrderingWhileWorkerIsSaturated() throws Exception {
        JobHandlerRegistry registry = new JobHandlerRegistry();
        CountDownLatch blockerStarted = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);
        List<String> executedOrder = Collections.synchronizedList(new ArrayList<>());

        registry.register("BLOCKER", ctx -> {
            blockerStarted.countDown();
            releaseBlocker.await(3, TimeUnit.SECONDS);
        });
        registry.register("WORK", ctx -> executedOrder.add(ctx.jobName()));

        try (JobExecutionEngine engine = new JobExecutionEngine(new PrioritySchedulingPolicy(), 1, registry)) {
            engine.start();

            Instant now = Instant.now();
            Job blocker = Job.builder("blocker", "BLOCKER").submittedAt(now.minusSeconds(5)).priority(5).build();
            CompletableFuture<JobExecutionResult> blockerFuture = engine.submit(blocker);
            assertThat(blockerStarted.await(2, TimeUnit.SECONDS)).isTrue();

            try {
                // Submit low-priority BEFORE high-priority while single worker is occupied
                Job low = Job.builder("low", "WORK").submittedAt(now.minusSeconds(2)).priority(1).build();
                Job high = Job.builder("high", "WORK").submittedAt(now.minusSeconds(1)).priority(10).build();
                CompletableFuture<JobExecutionResult> lowFuture = engine.submit(low);
                CompletableFuture<JobExecutionResult> highFuture = engine.submit(high);

                assertThat(engine.queuedJobsSnapshot()).containsExactly(high, low);
                releaseBlocker.countDown();

                CompletableFuture.allOf(blockerFuture, lowFuture, highFuture).get(5, TimeUnit.SECONDS);
                assertThat(executedOrder).containsExactly("high", "low");
            } finally {
                releaseBlocker.countDown();
            }
        }
    }

    @Test
    void shouldFailMissingHandlersAndCascadeFailureToDependents() throws Exception {
        JobHandlerRegistry registry = new JobHandlerRegistry();
        try (JobExecutionEngine engine = new JobExecutionEngine(new FcfsSchedulingPolicy(), 2, registry)) {
            engine.start();

            Instant now = Instant.now();
            Job root = Job.builder("missing-handler-job", "UNREGISTERED").submittedAt(now).build();
            Job child = Job.builder("downstream", "UNREGISTERED").submittedAt(now).addDependency(root.getId()).build();

            List<CompletableFuture<JobExecutionResult>> futures = engine.submitBatch(List.of(root, child));
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).get(5, TimeUnit.SECONDS);

            assertThat(root.getStatus()).isEqualTo(JobStatus.FAILED);
            assertThat(root.getLastError()).contains("No JobHandler registered for jobType: UNREGISTERED");
            assertThat(child.getStatus()).isEqualTo(JobStatus.FAILED);
        }
    }

    @Test
    void shouldCancelRunningJobAndCascadeToDependents() throws Exception {
        JobHandlerRegistry registry = new JobHandlerRegistry();
        CountDownLatch runningStarted = new CountDownLatch(1);
        registry.register("LONG", ctx -> {
            runningStarted.countDown();
            while (true) {
                ctx.throwIfCancelled();
                Thread.sleep(20);
            }
        });

        try (JobExecutionEngine engine = new JobExecutionEngine(
                new DependencyManager(DependencyFailurePolicy.KEEP_WAITING),
                new FcfsSchedulingPolicy(),
                1,
                registry,
                Clock.systemUTC(),
                Duration.ofMillis(25)
        )) {
            engine.start();

            Instant now = Instant.now();
            Job root = Job.builder("root", "LONG").submittedAt(now).build();
            Job child = Job.builder("child", "LONG").submittedAt(now).addDependency(root.getId()).build();

            List<CompletableFuture<JobExecutionResult>> futures = engine.submitBatch(List.of(root, child));
            assertThat(runningStarted.await(2, TimeUnit.SECONDS)).isTrue();

            assertThat(engine.cancel(root.getId(), "Abort pipeline")).isTrue();
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).get(5, TimeUnit.SECONDS);

            assertThat(root.getStatus()).isEqualTo(JobStatus.CANCELLED);
            assertThat(child.getStatus()).isEqualTo(JobStatus.CANCELLED);
        }
    }

    @Test
    void shouldPromoteAndExecuteFutureScheduledJobWhenTimeArrives() throws Exception {
        JobHandlerRegistry registry = new JobHandlerRegistry();
        registry.register("DELAYED", ctx -> {
        });

        try (JobExecutionEngine engine = new JobExecutionEngine(
                new DependencyManager(),
                new FcfsSchedulingPolicy(),
                1,
                registry,
                Clock.systemUTC(),
                Duration.ofMillis(20)
        )) {
            engine.start();

            Instant now = Instant.now();
            Job delayed = Job.builder("delayed", "DELAYED")
                    .submittedAt(now)
                    .scheduledAt(now.plusMillis(80))
                    .build();

            CompletableFuture<JobExecutionResult> future = engine.submit(delayed);
            assertThat(delayed.getStatus()).isEqualTo(JobStatus.WAITING);

            JobExecutionResult result = future.get(3, TimeUnit.SECONDS);
            assertThat(result.finalAttemptStatus()).isEqualTo(JobStatus.COMPLETED);
            assertThat(delayed.getStatus()).isEqualTo(JobStatus.COMPLETED);
            assertThat(engine.shutdown(Duration.ofSeconds(2))).isTrue();
        }
    }
}
