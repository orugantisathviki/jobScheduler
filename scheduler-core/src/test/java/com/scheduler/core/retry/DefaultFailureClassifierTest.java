package com.scheduler.core.retry;

import com.scheduler.core.exception.InvalidJobConfigurationException;
import com.scheduler.core.exception.JobTimeoutException;
import com.scheduler.core.exception.NonRetryableJobException;
import com.scheduler.core.model.JobId;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CancellationException;

import static org.assertj.core.api.Assertions.assertThat;

class DefaultFailureClassifierTest {

    @Test
    void shouldClassifyTransientAndPermanentFailuresCorrectly() {
        DefaultFailureClassifier classifier = DefaultFailureClassifier.defaults();

        assertThat(classifier.classify(new IOException("Connection reset"))).isEqualTo(FailureCategory.RETRYABLE);
        assertThat(classifier.classify(new RuntimeException("Downstream 503"))).isEqualTo(FailureCategory.RETRYABLE);
        assertThat(classifier.classify(new JobTimeoutException(JobId.generate(), Duration.ofSeconds(5))))
                .isEqualTo(FailureCategory.RETRYABLE);

        assertThat(classifier.classify(new NonRetryableJobException("Invalid payload schema")))
                .isEqualTo(FailureCategory.NON_RETRYABLE);
        assertThat(classifier.classify(new IllegalArgumentException("Bad argument")))
                .isEqualTo(FailureCategory.NON_RETRYABLE);
        assertThat(classifier.classify(new InvalidJobConfigurationException("Bad config")))
                .isEqualTo(FailureCategory.NON_RETRYABLE);
        assertThat(classifier.classify(new CancellationException("Cancelled")))
                .isEqualTo(FailureCategory.NON_RETRYABLE);
    }

    @Test
    void shouldInspectCauseChainAndSupportCustomNonRetryableTypes() {
        class CustomFatalException extends RuntimeException {
            CustomFatalException(String message) {
                super(message);
            }
        }

        DefaultFailureClassifier classifier = DefaultFailureClassifier.builder()
                .addNonRetryable(CustomFatalException.class)
                .build();

        RuntimeException wrapped = new RuntimeException("Wrapper", new CustomFatalException("Fatal cause"));
        assertThat(classifier.classify(wrapped)).isEqualTo(FailureCategory.NON_RETRYABLE);

        // Guard against cyclic cause chains
        RuntimeException nodeA = new RuntimeException("Cycle A");
        RuntimeException nodeB = new RuntimeException("Cycle B") {
            @Override
            public synchronized Throwable getCause() {
                return nodeA;
            }
        };
        nodeA.initCause(nodeB);
        assertThat(classifier.classify(nodeA)).isEqualTo(FailureCategory.RETRYABLE);
    }
}
