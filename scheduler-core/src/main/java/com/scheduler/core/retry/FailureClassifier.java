package com.scheduler.core.retry;

/**
 * Classifies exceptions thrown during job execution as {@link FailureCategory#RETRYABLE}
 * or {@link FailureCategory#NON_RETRYABLE}.
 */
@FunctionalInterface
public interface FailureClassifier {

    FailureCategory classify(Throwable failure);
}
