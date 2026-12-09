package com.scheduler.core.policy;

import com.scheduler.core.model.Job;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.Objects;

/**
 * Hybrid OS-inspired scheduling policy combining:
 * <ul>
 *     <li><b>Base priority</b> ({@code priorityWeight * priority})</li>
 *     <li><b>Aging</b> ({@code agingRatePerSecond * waitSeconds}) to prevent starvation of low-priority jobs</li>
 *     <li><b>Deadline awareness</b> (urgency ramps up as slack drops inside {@code deadlineWindow})</li>
 *     <li><b>Deterministic tie-breaking</b> by {@code submittedAt} (FCFS) then {@code JobId}</li>
 * </ul>
 */
public final class HybridSchedulingPolicy implements SchedulingPolicy {

    private final HybridPolicyConfig config;

    public HybridSchedulingPolicy() {
        this(HybridPolicyConfig.defaults());
    }

    public HybridSchedulingPolicy(HybridPolicyConfig config) {
        this.config = Objects.requireNonNull(config, "config must not be null");
    }

    @Override
    public SchedulingPolicyType type() {
        return SchedulingPolicyType.HYBRID;
    }

    @Override
    public boolean isTimeDependent() {
        return true;
    }

    public HybridPolicyConfig getConfig() {
        return config;
    }

    /**
     * Computes the composite scheduling urgency score for {@code job} at {@code referenceTime}.
     * Higher scores run earlier.
     */
    public double computeScore(Job job, Instant referenceTime) {
        Objects.requireNonNull(job, "job must not be null");
        Objects.requireNonNull(referenceTime, "referenceTime must not be null");

        double priorityScore = config.priorityWeight() * job.getPriority();
        double agingScore = computeAgingScore(job, referenceTime);
        double deadlineScore = computeDeadlineScore(job, referenceTime);
        return priorityScore + agingScore + deadlineScore;
    }

    private double computeAgingScore(Job job, Instant referenceTime) {
        Instant scheduledAt = job.getScheduledAt();
        Instant waitOrigin = scheduledAt.isAfter(job.getSubmittedAt()) ? scheduledAt : job.getSubmittedAt();
        long waitMillis = Duration.between(waitOrigin, referenceTime).toMillis();
        double waitSeconds = Math.max(0.0, waitMillis / 1000.0);
        return config.agingRatePerSecond() * waitSeconds;
    }

    private double computeDeadlineScore(Job job, Instant referenceTime) {
        return job.getDeadline()
                .map(deadline -> {
                    double windowSeconds = config.deadlineWindow().toMillis() / 1000.0;
                    double slackSeconds = Duration.between(referenceTime, deadline).toMillis() / 1000.0;
                    if (slackSeconds >= windowSeconds) {
                        return 0.0;
                    }
                    if (slackSeconds > 0.0) {
                        return config.deadlineUrgencyWeight() * (1.0 - (slackSeconds / windowSeconds));
                    }
                    double overdueRatio = Math.min(0.5, (-slackSeconds) / windowSeconds);
                    return config.deadlineUrgencyWeight() * (1.0 + overdueRatio);
                })
                .orElse(0.0);
    }

    @Override
    public Comparator<Job> comparator(Instant referenceTime) {
        final Instant frozenTime = Objects.requireNonNull(referenceTime, "referenceTime must not be null");
        return (a, b) -> {
            double scoreA = computeScore(a, frozenTime);
            double scoreB = computeScore(b, frozenTime);
            int byScoreDesc = Double.compare(scoreB, scoreA);
            if (byScoreDesc != 0) {
                return byScoreDesc;
            }
            int bySubmittedAt = a.getSubmittedAt().compareTo(b.getSubmittedAt());
            if (bySubmittedAt != 0) {
                return bySubmittedAt;
            }
            return a.getId().value().compareTo(b.getId().value());
        };
    }
}
