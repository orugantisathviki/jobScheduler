package com.scheduler.core.retry;

import com.scheduler.core.exception.InvalidJobConfigurationException;
import com.scheduler.core.exception.InvalidStateTransitionException;
import com.scheduler.core.exception.NonRetryableJobException;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;

/**
 * Default {@link FailureClassifier} inspecting an exception and its cause chain against a
 * configured set of non-retryable exception types.
 */
public final class DefaultFailureClassifier implements FailureClassifier {

    private static final int MAX_CAUSE_DEPTH = 32;

    private final Set<Class<? extends Throwable>> nonRetryableTypes;

    private DefaultFailureClassifier(Set<Class<? extends Throwable>> nonRetryableTypes) {
        this.nonRetryableTypes = Collections.unmodifiableSet(new LinkedHashSet<>(nonRetryableTypes));
    }

    public static DefaultFailureClassifier defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public FailureCategory classify(Throwable failure) {
        if (failure == null) {
            return FailureCategory.RETRYABLE;
        }
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = failure;
        int depth = 0;
        while (current != null && depth < MAX_CAUSE_DEPTH && visited.add(current)) {
            for (Class<? extends Throwable> nonRetryableType : nonRetryableTypes) {
                if (nonRetryableType.isAssignableFrom(current.getClass())) {
                    return FailureCategory.NON_RETRYABLE;
                }
            }
            current = current.getCause();
            depth++;
        }
        return FailureCategory.RETRYABLE;
    }

    public Set<Class<? extends Throwable>> nonRetryableTypes() {
        return nonRetryableTypes;
    }

    public static final class Builder {
        private final Set<Class<? extends Throwable>> nonRetryableTypes = new LinkedHashSet<>();

        private Builder() {
            nonRetryableTypes.add(NonRetryableJobException.class);
            nonRetryableTypes.add(InvalidJobConfigurationException.class);
            nonRetryableTypes.add(InvalidStateTransitionException.class);
            nonRetryableTypes.add(CancellationException.class);
            nonRetryableTypes.add(IllegalArgumentException.class);
        }

        public Builder addNonRetryable(Class<? extends Throwable> exceptionClass) {
            Objects.requireNonNull(exceptionClass, "exceptionClass must not be null");
            nonRetryableTypes.add(exceptionClass);
            return this;
        }

        public Builder clearDefaults() {
            nonRetryableTypes.clear();
            return this;
        }

        public DefaultFailureClassifier build() {
            return new DefaultFailureClassifier(nonRetryableTypes);
        }
    }
}
