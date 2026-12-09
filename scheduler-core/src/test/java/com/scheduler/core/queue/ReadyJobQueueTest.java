package com.scheduler.core.queue;

import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobId;
import com.scheduler.core.policy.FcfsSchedulingPolicy;
import com.scheduler.core.policy.HybridSchedulingPolicy;
import com.scheduler.core.policy.PrioritySchedulingPolicy;
import com.scheduler.core.policy.SchedulingPolicyType;
import com.scheduler.core.policy.SjfSchedulingPolicy;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReadyJobQueueTest {

    private static final Instant T0 = Instant.parse("2026-01-01T10:00:00Z");

    private Job readyJob(String name, int priority, Instant submittedAt, Duration duration) {
        Job job = Job.builder(name, "TASK")
                .priority(priority)
                .submittedAt(submittedAt)
                .estimatedDuration(duration)
                .build();
        job.promoteToReady(submittedAt, true, "Ready");
        return job;
    }

    @Test
    void shouldRejectNonReadyJobsAndDuplicateEnqueues() {
        ReadyJobQueue queue = new ReadyJobQueue(new FcfsSchedulingPolicy(), T0);

        Job created = Job.builder("created", "TASK").submittedAt(T0).build();
        assertThatThrownBy(() -> queue.enqueue(created, T0))
                .isInstanceOf(IllegalStateException.class);

        Job ready = readyJob("ready", 5, T0, Duration.ofSeconds(1));
        assertThat(queue.enqueue(ready, T0)).isTrue();
        assertThat(queue.enqueue(ready, T0)).isFalse();
        assertThat(queue.size()).isEqualTo(1);
    }

    @Test
    void shouldSkipJobsCancelledExternallyAndSupportExplicitRemove() {
        ReadyJobQueue queue = new ReadyJobQueue(new PrioritySchedulingPolicy(), T0);

        Job highest = readyJob("highest", 10, T0, Duration.ofSeconds(5));
        Job middle = readyJob("middle", 6, T0, Duration.ofSeconds(5));
        Job lowest = readyJob("lowest", 2, T0, Duration.ofSeconds(5));

        queue.enqueue(lowest, T0);
        queue.enqueue(middle, T0);
        queue.enqueue(highest, T0);

        // External cancellation while sitting inside the queue
        highest.cancel(T0.plusSeconds(1), "User cancelled");
        // Explicit removal from queue
        assertThat(queue.remove(middle.getId())).isTrue();
        assertThat(queue.remove(middle.getId())).isFalse();

        assertThat(queue.peek(T0.plusSeconds(1))).contains(lowest);
        assertThat(queue.poll(T0.plusSeconds(1))).contains(lowest);
        assertThat(queue.poll(T0.plusSeconds(1))).isEmpty();
        assertThat(queue.isEmpty()).isTrue();
    }

    @Test
    void shouldRebalanceAutomaticallyAsTimeAdvancesForAgingAndDeadlines() {
        ReadyJobQueue queue = new ReadyJobQueue(
                new HybridSchedulingPolicy(),
                T0,
                Duration.ofSeconds(1)
        );

        Job low = readyJob("low", 1, T0, Duration.ofSeconds(10));
        Job high = readyJob("high", 10, T0.plusSeconds(50), Duration.ofSeconds(10));
        queue.enqueue(low, T0);
        queue.enqueue(high, T0.plusSeconds(50));

        // At t=50: low = 10 + 50 = 60, high = 100 + 0 = 100 -> high leads
        assertThat(queue.peek(T0.plusSeconds(50))).contains(high);

        // At t=120: low (10 + 120 = 130) beats a newly arrived high-priority job (100 + 0 = 100)
        Job newestHigh = readyJob("newest-high", 10, T0.plusSeconds(120), Duration.ofSeconds(10));
        queue.enqueue(newestHigh, T0.plusSeconds(120));

        assertThat(queue.poll(T0.plusSeconds(120))).contains(high);
        assertThat(queue.poll(T0.plusSeconds(120))).contains(low);
        assertThat(queue.poll(T0.plusSeconds(120))).contains(newestHigh);

        // Verify heap re-orders already-queued jobs when deadline urgency ramps up over time
        Job mediumNoDeadline = readyJob("med-no-deadline", 8, T0, Duration.ofSeconds(5));
        Job lowWithDeadline = Job.builder("low-with-deadline", "TASK")
                .priority(4)
                .submittedAt(T0)
                .deadline(T0.plusSeconds(400))
                .build();
        lowWithDeadline.promoteToReady(T0, true, "Ready");

        queue.enqueue(mediumNoDeadline, T0);
        queue.enqueue(lowWithDeadline, T0);

        // At t=0: deadline > 300s away so deadlineScore=0 -> med(80) > low(40)
        assertThat(queue.peek(T0)).contains(mediumNoDeadline);

        // At t=390s: slack=10s -> deadlineScore = 50*(1 - 10/300) = 48.33 -> low(40+390+48.33=478.33) > med(80+390=470)
        assertThat(queue.poll(T0.plusSeconds(390))).contains(lowWithDeadline);
        assertThat(queue.poll(T0.plusSeconds(390))).contains(mediumNoDeadline);
    }

    @Test
    void shouldSwitchPolicyDynamicallyAndReturnOrderedSnapshot() {
        ReadyJobQueue queue = new ReadyJobQueue(new FcfsSchedulingPolicy(), T0);

        Job firstLongLow = readyJob("first-long-low", 2, T0, Duration.ofSeconds(100));
        Job secondMedMid = readyJob("second-med-mid", 6, T0.plusSeconds(1), Duration.ofSeconds(30));
        Job thirdShortHigh = readyJob("third-short-high", 9, T0.plusSeconds(2), Duration.ofSeconds(5));

        queue.enqueue(thirdShortHigh, T0.plusSeconds(2));
        queue.enqueue(secondMedMid, T0.plusSeconds(2));
        queue.enqueue(firstLongLow, T0.plusSeconds(2));

        assertThat(queue.activePolicyType()).isEqualTo(SchedulingPolicyType.FCFS);
        assertThat(queue.snapshot(T0.plusSeconds(3)))
                .containsExactly(firstLongLow, secondMedMid, thirdShortHigh);

        queue.switchPolicy(new SjfSchedulingPolicy(), T0.plusSeconds(3));
        assertThat(queue.activePolicyType()).isEqualTo(SchedulingPolicyType.SJF);
        assertThat(queue.snapshot(T0.plusSeconds(3)))
                .containsExactly(thirdShortHigh, secondMedMid, firstLongLow);

        queue.switchPolicy(new PrioritySchedulingPolicy(), T0.plusSeconds(4));
        assertThat(queue.poll(T0.plusSeconds(4))).contains(thirdShortHigh);
        assertThat(queue.poll(T0.plusSeconds(4))).contains(secondMedMid);
        assertThat(queue.poll(T0.plusSeconds(4))).contains(firstLongLow);
    }

    @Test
    void concurrentEnqueueAndPollShouldDeliverEveryJobExactlyOnce() throws Exception {
        ReadyJobQueue queue = new ReadyJobQueue(new HybridSchedulingPolicy(), T0, Duration.ZERO);
        int totalJobs = 200;
        List<Job> allJobs = new ArrayList<>(totalJobs);
        for (int i = 0; i < totalJobs; i++) {
            allJobs.add(readyJob("job-" + i, (i % 10) + 1, T0.plusMillis(i), Duration.ofSeconds(i % 20)));
        }

        Set<JobId> polledIds = Collections.synchronizedSet(new HashSet<>());
        CountDownLatch producersDone = new CountDownLatch(4);

        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int p = 0; p < 4; p++) {
                int start = p * 50;
                int end = start + 50;
                futures.add(pool.submit(() -> {
                    try {
                        for (int i = start; i < end; i++) {
                            queue.enqueue(allJobs.get(i), T0.plusSeconds(1));
                        }
                    } finally {
                        producersDone.countDown();
                    }
                }));
            }

            for (int c = 0; c < 4; c++) {
                futures.add(pool.submit(() -> {
                    Instant tick = T0.plusSeconds(2);
                    while (producersDone.getCount() > 0 || !queue.isEmpty()) {
                        queue.poll(tick).ifPresent(job -> {
                            boolean unique = polledIds.add(job.getId());
                            assertThat(unique).isTrue();
                        });
                    }
                }));
            }

            for (Future<?> future : futures) {
                future.get();
            }
        }

        assertThat(polledIds).hasSize(totalJobs);
        assertThat(queue.isEmpty()).isTrue();
    }
}
