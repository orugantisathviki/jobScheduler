package com.scheduler.core.policy;

import com.scheduler.core.exception.InvalidJobConfigurationException;
import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobId;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SchedulingPoliciesTest {

    private static final Instant T0 = Instant.parse("2026-01-01T10:00:00Z");

    @Test
    void fcfsShouldOrderBySubmittedAtThenJobId() {
        SchedulingPolicy policy = new FcfsSchedulingPolicy();
        assertThat(policy.type()).isEqualTo(SchedulingPolicyType.FCFS);
        assertThat(policy.isTimeDependent()).isFalse();

        JobId smallerId = new JobId(UUID.fromString("00000000-0000-0000-0000-000000000001"));
        JobId largerId = new JobId(UUID.fromString("00000000-0000-0000-0000-000000000002"));

        Job third = Job.builder("third", "T").id(largerId).submittedAt(T0.plusSeconds(10)).priority(10).build();
        Job second = Job.builder("second", "T").id(smallerId).submittedAt(T0.plusSeconds(10)).priority(1).build();
        Job first = Job.builder("first", "T").submittedAt(T0).priority(1).build();

        List<Job> sorted = List.of(third, second, first).stream()
                .sorted(policy.comparator(T0.plusSeconds(20)))
                .toList();

        assertThat(sorted).containsExactly(first, second, third);
    }

    @Test
    void sjfShouldOrderByEstimatedDurationThenSubmittedAt() {
        SchedulingPolicy policy = new SjfSchedulingPolicy();
        assertThat(policy.type()).isEqualTo(SchedulingPolicyType.SJF);

        Job longJob = Job.builder("long", "T")
                .submittedAt(T0)
                .estimatedDuration(Duration.ofSeconds(120))
                .build();
        Job shortLater = Job.builder("short-later", "T")
                .submittedAt(T0.plusSeconds(5))
                .estimatedDuration(Duration.ofSeconds(10))
                .build();
        Job shortEarlier = Job.builder("short-earlier", "T")
                .submittedAt(T0.plusSeconds(1))
                .estimatedDuration(Duration.ofSeconds(10))
                .build();

        List<Job> sorted = List.of(longJob, shortLater, shortEarlier).stream()
                .sorted(policy.comparator(T0.plusSeconds(20)))
                .toList();

        assertThat(sorted).containsExactly(shortEarlier, shortLater, longJob);
    }

    @Test
    void priorityPolicyShouldOrderHighestPriorityFirstThenSubmittedAt() {
        SchedulingPolicy policy = new PrioritySchedulingPolicy();
        assertThat(policy.type()).isEqualTo(SchedulingPolicyType.PRIORITY);

        Job low = Job.builder("low", "T").submittedAt(T0).priority(2).build();
        Job highLater = Job.builder("high-later", "T").submittedAt(T0.plusSeconds(10)).priority(9).build();
        Job highEarlier = Job.builder("high-earlier", "T").submittedAt(T0.plusSeconds(2)).priority(9).build();

        List<Job> sorted = List.of(low, highLater, highEarlier).stream()
                .sorted(policy.comparator(T0.plusSeconds(20)))
                .toList();

        assertThat(sorted).containsExactly(highEarlier, highLater, low);
    }

    @Test
    void hybridConfigShouldRejectInvalidWeightsAndWindows() {
        assertThatThrownBy(() -> new HybridPolicyConfig(-1, 1, 1, Duration.ofMinutes(1)))
                .isInstanceOf(InvalidJobConfigurationException.class);
        assertThatThrownBy(() -> new HybridPolicyConfig(1, Double.NaN, 1, Duration.ofMinutes(1)))
                .isInstanceOf(InvalidJobConfigurationException.class);
        assertThatThrownBy(() -> new HybridPolicyConfig(1, 1, Double.POSITIVE_INFINITY, Duration.ofMinutes(1)))
                .isInstanceOf(InvalidJobConfigurationException.class);
        assertThatThrownBy(() -> new HybridPolicyConfig(1, 1, 1, Duration.ZERO))
                .isInstanceOf(InvalidJobConfigurationException.class);
    }

    @Test
    void hybridShouldPreventStarvationViaAging() {
        HybridSchedulingPolicy policy = new HybridSchedulingPolicy();
        assertThat(policy.type()).isEqualTo(SchedulingPolicyType.HYBRID);
        assertThat(policy.isTimeDependent()).isTrue();

        Job starvingLowPriority = Job.builder("low-old", "T")
                .submittedAt(T0)
                .priority(1)
                .build();
        Job freshHighPriority = Job.builder("high-new", "T")
                .submittedAt(T0.plusSeconds(120))
                .priority(10)
                .build();

        // At t=120s: low=10 + 120 = 130, high=100 + 0 = 100 -> low wins despite lower base priority
        List<Job> sorted = List.of(freshHighPriority, starvingLowPriority).stream()
                .sorted(policy.comparator(T0.plusSeconds(120)))
                .toList();

        assertThat(sorted).containsExactly(starvingLowPriority, freshHighPriority);
    }

    @Test
    void hybridShouldNotAgeDelayedJobBeforeItsScheduledTime() {
        HybridSchedulingPolicy policy = new HybridSchedulingPolicy();

        Job delayedJob = Job.builder("delayed", "T")
                .submittedAt(T0)
                .scheduledAt(T0.plusSeconds(100))
                .priority(5)
                .build();
        Job immediateJob = Job.builder("immediate", "T")
                .submittedAt(T0.plusSeconds(50))
                .priority(5)
                .build();

        Instant evalTime = T0.plusSeconds(100);
        // delayedJob has waited 0s since scheduledAt; immediateJob has waited 50s since submittedAt
        assertThat(policy.computeScore(immediateJob, evalTime))
                .isGreaterThan(policy.computeScore(delayedJob, evalTime));
    }

    @Test
    void hybridShouldPrioritizeImminentAndOverdueDeadlines() {
        HybridSchedulingPolicy policy = new HybridSchedulingPolicy();

        Job relaxedDeadline = Job.builder("relaxed", "T")
                .submittedAt(T0)
                .priority(6)
                .deadline(T0.plusSeconds(600))
                .build();
        Job urgentDeadline = Job.builder("urgent", "T")
                .submittedAt(T0)
                .priority(5)
                .deadline(T0.plusSeconds(60))
                .build();
        Job overdueJob = Job.builder("overdue", "T")
                .submittedAt(T0)
                .priority(5)
                .deadline(T0.plusSeconds(10))
                .build();

        Instant evalTime = T0.plusSeconds(30);
        List<Job> sorted = List.of(relaxedDeadline, urgentDeadline, overdueJob).stream()
                .sorted(policy.comparator(evalTime))
                .toList();

        assertThat(sorted).containsExactly(overdueJob, urgentDeadline, relaxedDeadline);
    }

    @Test
    void hybridShouldUseSubmissionTimeAsDeterministicTieBreaker() {
        HybridSchedulingPolicy policy = new HybridSchedulingPolicy(
                new HybridPolicyConfig(10.0, 0.0, 0.0, Duration.ofMinutes(5))
        );

        Job later = Job.builder("later", "T").submittedAt(T0.plusSeconds(10)).priority(5).build();
        Job earlier = Job.builder("earlier", "T").submittedAt(T0.plusSeconds(5)).priority(5).build();

        List<Job> sorted = List.of(later, earlier).stream()
                .sorted(policy.comparator(T0.plusSeconds(20)))
                .toList();

        assertThat(sorted).containsExactly(earlier, later);
    }
}
