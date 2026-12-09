package com.scheduler.core.policy;

import com.scheduler.core.exception.InvalidJobConfigurationException;

import java.time.Duration;

/**
 * Immutable weights and horizon configuration for {@link HybridSchedulingPolicy}.
 */
public record HybridPolicyConfig(
        double priorityWeight,
        double agingRatePerSecond,
        double deadlineUrgencyWeight,
        Duration deadlineWindow
) {

    public HybridPolicyConfig {
        if (Double.isNaN(priorityWeight) || Double.isInfinite(priorityWeight) || priorityWeight < 0) {
            throw new InvalidJobConfigurationException("priorityWeight must be finite and >= 0");
        }
        if (Double.isNaN(agingRatePerSecond) || Double.isInfinite(agingRatePerSecond) || agingRatePerSecond < 0) {
            throw new InvalidJobConfigurationException("agingRatePerSecond must be finite and >= 0");
        }
        if (Double.isNaN(deadlineUrgencyWeight) || Double.isInfinite(deadlineUrgencyWeight) || deadlineUrgencyWeight < 0) {
            throw new InvalidJobConfigurationException("deadlineUrgencyWeight must be finite and >= 0");
        }
        if (deadlineWindow == null || deadlineWindow.isZero() || deadlineWindow.isNegative()) {
            throw new InvalidJobConfigurationException("deadlineWindow must be strictly positive");
        }
    }

    public static HybridPolicyConfig defaults() {
        return new HybridPolicyConfig(
                10.0,
                1.0,
                50.0,
                Duration.ofMinutes(5)
        );
    }
}
