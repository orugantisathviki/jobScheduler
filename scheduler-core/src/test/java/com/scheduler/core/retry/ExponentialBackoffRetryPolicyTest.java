package com.scheduler.core.retry;

import com.scheduler.core.exception.InvalidJobConfigurationException;
import com.scheduler.core.model.RetryDecision;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExponentialBackoffRetryPolicyTest {

    private static final Instant T0 = Instant.parse("2026-01-01T12:00:00Z");

    @Test
    void shouldComputeDeterministicExponentialBackoffWithMaxDelayCap() {
        ExponentialBackoffRetryPolicy policy = ExponentialBackoffRetryPolicy.builder()
                .initialDelay(Duration.ofSeconds(1))
                .maxDelay(Duration.ofSeconds(10))
                .multiplier(2.0)
                .jitterFactor(0.0)
                .build();

        assertThat(policy.computeDelay(1)).isEqualTo(Duration.ofSeconds(1));
        assertThat(policy.computeDelay(2)).isEqualTo(Duration.ofSeconds(2));
        assertThat(policy.computeDelay(3)).isEqualTo(Duration.ofSeconds(4));
        assertThat(policy.computeDelay(4)).isEqualTo(Duration.ofSeconds(8));
        assertThat(policy.computeDelay(5)).isEqualTo(Duration.ofSeconds(10));
        // Huge retry number must safely clamp to maxDelay without overflow
        assertThat(policy.computeDelay(10_000)).isEqualTo(Duration.ofSeconds(10));
    }

    @Test
    void shouldEnforceBoundedJitterAroundBaseDelay() {
        AtomicReference<Double> sample = new AtomicReference<>(0.0);
        ExponentialBackoffRetryPolicy policy = ExponentialBackoffRetryPolicy.builder()
                .initialDelay(Duration.ofSeconds(10))
                .maxDelay(Duration.ofSeconds(25))
                .multiplier(2.0)
                .jitterFactor(0.25)
                .randomSupplier(sample::get)
                .build();

        // Retry #1 base = 10s -> bounds [7.5s, 12.5s]
        sample.set(0.0);
        assertThat(policy.computeDelay(1)).isEqualTo(Duration.ofMillis(7_500));
        sample.set(0.5);
        assertThat(policy.computeDelay(1)).isEqualTo(Duration.ofMillis(10_000));
        sample.set(1.0);
        assertThat(policy.computeDelay(1)).isEqualTo(Duration.ofMillis(12_500));

        // Retry #2 base = 20s -> bounds [15s, min(25s, 25s)]
        sample.set(0.0);
        assertThat(policy.computeDelay(2)).isEqualTo(Duration.ofSeconds(15));
        sample.set(1.0);
        assertThat(policy.computeDelay(2)).isEqualTo(Duration.ofSeconds(25));

        // Randomized sampling check across 500 draws
        ExponentialBackoffRetryPolicy randomPolicy = ExponentialBackoffRetryPolicy.builder()
                .initialDelay(Duration.ofSeconds(4))
                .maxDelay(Duration.ofSeconds(10))
                .multiplier(2.0)
                .jitterFactor(0.2)
                .build();
        for (int i = 0; i < 500; i++) {
            Duration retry2Delay = randomPolicy.computeDelay(2); // base = 8s -> [6.4s, 9.6s]
            assertThat(retry2Delay).isBetween(Duration.ofMillis(6_400), Duration.ofMillis(9_600));
        }
    }

    @Test
    void evaluateShouldRespectJobMaxRetriesPolicyCapAndNonRetryableCategory() {
        ExponentialBackoffRetryPolicy policy = ExponentialBackoffRetryPolicy.builder()
                .maxRetriesCap(2)
                .initialDelay(Duration.ofSeconds(5))
                .maxDelay(Duration.ofSeconds(30))
                .multiplier(2.0)
                .build();

        // Initial attempt failed (completedRetries = 0), jobMaxRetries = 4, capped to 2
        RetryPolicy.RetryPlan retry1 = policy.evaluate(0, 4, FailureCategory.RETRYABLE, T0);
        assertThat(retry1.shouldRetry()).isTrue();
        assertThat(retry1.decision()).isEqualTo(RetryDecision.SCHEDULED_RETRY);
        assertThat(retry1.delay()).isEqualTo(Duration.ofSeconds(5));
        assertThat(retry1.nextRetryAt()).isEqualTo(T0.plusSeconds(5));

        // Retry #1 failed (completedRetries = 1)
        RetryPolicy.RetryPlan retry2 = policy.evaluate(1, 4, FailureCategory.RETRYABLE, T0.plusSeconds(5));
        assertThat(retry2.shouldRetry()).isTrue();
        assertThat(retry2.delay()).isEqualTo(Duration.ofSeconds(10));

        // Retry #2 failed (completedRetries = 2 == cap) -> exhausted
        RetryPolicy.RetryPlan exhausted = policy.evaluate(2, 4, FailureCategory.RETRYABLE, T0.plusSeconds(15));
        assertThat(exhausted.shouldRetry()).isFalse();
        assertThat(exhausted.decision()).isEqualTo(RetryDecision.EXHAUSTED_RETRIES);
        assertThat(exhausted.nextRetryAt()).isNull();

        // Non-retryable error never schedules retry even with budget left
        RetryPolicy.RetryPlan nonRetryable = policy.evaluate(0, 4, FailureCategory.NON_RETRYABLE, T0);
        assertThat(nonRetryable.shouldRetry()).isFalse();
        assertThat(nonRetryable.decision()).isEqualTo(RetryDecision.NON_RETRYABLE_ERROR);
    }

    @Test
    void builderShouldValidateConfigurationInvariants() {
        assertThatThrownBy(() -> ExponentialBackoffRetryPolicy.builder().maxRetriesCap(-1).build())
                .isInstanceOf(InvalidJobConfigurationException.class);
        assertThatThrownBy(() -> ExponentialBackoffRetryPolicy.builder().initialDelay(Duration.ofSeconds(-1)).build())
                .isInstanceOf(InvalidJobConfigurationException.class);
        assertThatThrownBy(() -> ExponentialBackoffRetryPolicy.builder()
                .initialDelay(Duration.ofSeconds(10))
                .maxDelay(Duration.ofSeconds(5))
                .build())
                .isInstanceOf(InvalidJobConfigurationException.class);
        assertThatThrownBy(() -> ExponentialBackoffRetryPolicy.builder().multiplier(0.5).build())
                .isInstanceOf(InvalidJobConfigurationException.class);
        assertThatThrownBy(() -> ExponentialBackoffRetryPolicy.builder().jitterFactor(1.1).build())
                .isInstanceOf(InvalidJobConfigurationException.class);
    }
}
