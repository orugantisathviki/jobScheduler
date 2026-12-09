package com.scheduler.core.retry;

import com.scheduler.core.exception.InvalidJobConfigurationException;
import com.scheduler.core.model.RetryDecision;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

/**
 * Exponential backoff {@link RetryPolicy} with configurable max-retry cap, initial delay,
 * maximum delay cap, multiplier, and optional symmetric bounded jitter.
 */
public final class ExponentialBackoffRetryPolicy implements RetryPolicy {

    private final int maxRetriesCap;
    private final Duration initialDelay;
    private final Duration maxDelay;
    private final double multiplier;
    private final double jitterFactor;
    private final DoubleSupplier randomSupplier;

    private ExponentialBackoffRetryPolicy(Builder builder) {
        this.maxRetriesCap = builder.maxRetriesCap;
        this.initialDelay = builder.initialDelay;
        this.maxDelay = builder.maxDelay;
        this.multiplier = builder.multiplier;
        this.jitterFactor = builder.jitterFactor;
        this.randomSupplier = builder.randomSupplier;
    }

    public static ExponentialBackoffRetryPolicy defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public RetryPlan evaluate(
            int completedRetries,
            int jobMaxRetries,
            FailureCategory failureCategory,
            Instant failureTime
    ) {
        Objects.requireNonNull(failureCategory, "failureCategory must not be null");
        Objects.requireNonNull(failureTime, "failureTime must not be null");
        if (completedRetries < 0 || jobMaxRetries < 0) {
            throw new IllegalArgumentException("Retry counts must be non-negative");
        }

        if (failureCategory == FailureCategory.NON_RETRYABLE) {
            return new RetryPlan(false, RetryDecision.NON_RETRYABLE_ERROR, Duration.ZERO, null);
        }

        int effectiveMaxRetries = Math.min(jobMaxRetries, maxRetriesCap);
        if (completedRetries >= effectiveMaxRetries) {
            return new RetryPlan(false, RetryDecision.EXHAUSTED_RETRIES, Duration.ZERO, null);
        }

        int nextRetryNumber = completedRetries + 1;
        Duration delay = computeDelay(nextRetryNumber);
        return new RetryPlan(true, RetryDecision.SCHEDULED_RETRY, delay, failureTime.plus(delay));
    }

    /**
     * Computes backoff delay for the 1-based {@code retryNumber}
     * ({@code 1} = first retry after initial attempt fails).
     */
    public Duration computeDelay(int retryNumber) {
        if (retryNumber < 1) {
            throw new IllegalArgumentException("retryNumber must be >= 1, got " + retryNumber);
        }
        double initialNanos = initialDelay.toNanos();
        double maxNanos = maxDelay.toNanos();
        double rawNanos = initialNanos * Math.pow(multiplier, retryNumber - 1);
        double cappedNanos = (Double.isNaN(rawNanos) || Double.isInfinite(rawNanos))
                ? maxNanos
                : Math.min(maxNanos, rawNanos);

        if (jitterFactor == 0.0) {
            return Duration.ofNanos(Math.round(cappedNanos));
        }

        double sample = Math.max(0.0, Math.min(1.0, randomSupplier.getAsDouble()));
        double jitterMultiplier = (1.0 - jitterFactor) + (2.0 * jitterFactor * sample);
        double jitteredNanos = Math.max(0.0, Math.min(maxNanos, cappedNanos * jitterMultiplier));
        return Duration.ofNanos(Math.round(jitteredNanos));
    }

    public int maxRetriesCap() {
        return maxRetriesCap;
    }

    public Duration initialDelay() {
        return initialDelay;
    }

    public Duration maxDelay() {
        return maxDelay;
    }

    public double multiplier() {
        return multiplier;
    }

    public double jitterFactor() {
        return jitterFactor;
    }

    public static final class Builder {
        private int maxRetriesCap = Integer.MAX_VALUE;
        private Duration initialDelay = Duration.ofSeconds(1);
        private Duration maxDelay = Duration.ofMinutes(5);
        private double multiplier = 2.0;
        private double jitterFactor = 0.0;
        private DoubleSupplier randomSupplier = () -> ThreadLocalRandom.current().nextDouble();

        private Builder() {
        }

        public Builder maxRetriesCap(int maxRetriesCap) {
            this.maxRetriesCap = maxRetriesCap;
            return this;
        }

        public Builder initialDelay(Duration initialDelay) {
            this.initialDelay = initialDelay;
            return this;
        }

        public Builder maxDelay(Duration maxDelay) {
            this.maxDelay = maxDelay;
            return this;
        }

        public Builder multiplier(double multiplier) {
            this.multiplier = multiplier;
            return this;
        }

        public Builder jitterFactor(double jitterFactor) {
            this.jitterFactor = jitterFactor;
            return this;
        }

        public Builder randomSupplier(DoubleSupplier randomSupplier) {
            this.randomSupplier = randomSupplier;
            return this;
        }

        public ExponentialBackoffRetryPolicy build() {
            if (maxRetriesCap < 0) {
                throw new InvalidJobConfigurationException("maxRetriesCap must be >= 0");
            }
            if (initialDelay == null || initialDelay.isNegative()) {
                throw new InvalidJobConfigurationException("initialDelay must be non-null and >= 0");
            }
            if (maxDelay == null || maxDelay.isNegative() || maxDelay.compareTo(initialDelay) < 0) {
                throw new InvalidJobConfigurationException("maxDelay must be >= initialDelay");
            }
            if (Double.isNaN(multiplier) || Double.isInfinite(multiplier) || multiplier < 1.0) {
                throw new InvalidJobConfigurationException("multiplier must be finite and >= 1.0");
            }
            if (Double.isNaN(jitterFactor) || Double.isInfinite(jitterFactor) || jitterFactor < 0.0 || jitterFactor > 1.0) {
                throw new InvalidJobConfigurationException("jitterFactor must be between 0.0 and 1.0");
            }
            Objects.requireNonNull(randomSupplier, "randomSupplier must not be null");
            return new ExponentialBackoffRetryPolicy(this);
        }
    }
}
