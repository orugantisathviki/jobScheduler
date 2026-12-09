package com.scheduler.api.config;

import com.scheduler.core.dependency.DependencyFailurePolicy;
import com.scheduler.core.policy.SchedulingPolicyType;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Externalized configuration properties for the scheduling engine.
 */
@ConfigurationProperties(prefix = "scheduler")
public class SchedulerProperties {

    private int workerCount = 4;
    private SchedulingPolicyType defaultPolicy = SchedulingPolicyType.HYBRID;
    private DependencyFailurePolicy failurePolicy = DependencyFailurePolicy.FAIL_CASCADE;
    private long schedulePollIntervalMs = 100;
    private RetryProperties retry = new RetryProperties();
    private PersistenceProperties persistence = new PersistenceProperties();

    public int getWorkerCount() {
        return workerCount;
    }

    public void setWorkerCount(int workerCount) {
        this.workerCount = workerCount;
    }

    public SchedulingPolicyType getDefaultPolicy() {
        return defaultPolicy;
    }

    public void setDefaultPolicy(SchedulingPolicyType defaultPolicy) {
        this.defaultPolicy = defaultPolicy;
    }

    public DependencyFailurePolicy getFailurePolicy() {
        return failurePolicy;
    }

    public void setFailurePolicy(DependencyFailurePolicy failurePolicy) {
        this.failurePolicy = failurePolicy;
    }

    public long getSchedulePollIntervalMs() {
        return schedulePollIntervalMs;
    }

    public void setSchedulePollIntervalMs(long schedulePollIntervalMs) {
        this.schedulePollIntervalMs = schedulePollIntervalMs;
    }

    public RetryProperties getRetry() {
        return retry;
    }

    public void setRetry(RetryProperties retry) {
        this.retry = retry;
    }

    public PersistenceProperties getPersistence() {
        return persistence;
    }

    public void setPersistence(PersistenceProperties persistence) {
        this.persistence = persistence;
    }

    public static class PersistenceProperties {
        private boolean enabled = true;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }

    public static class RetryProperties {
        private long initialDelayMs = 1000;
        private long maxDelayMs = 60000;
        private double multiplier = 2.0;
        private double jitterFactor = 0.1;

        public long getInitialDelayMs() {
            return initialDelayMs;
        }

        public void setInitialDelayMs(long initialDelayMs) {
            this.initialDelayMs = initialDelayMs;
        }

        public long getMaxDelayMs() {
            return maxDelayMs;
        }

        public void setMaxDelayMs(long maxDelayMs) {
            this.maxDelayMs = maxDelayMs;
        }

        public double getMultiplier() {
            return multiplier;
        }

        public void setMultiplier(double multiplier) {
            this.multiplier = multiplier;
        }

        public double getJitterFactor() {
            return jitterFactor;
        }

        public void setJitterFactor(double jitterFactor) {
            this.jitterFactor = jitterFactor;
        }
    }
}
