package com.scheduler.core.execution;

import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Thread-safe registry mapping {@code jobType} identifiers to {@link JobHandler} implementations.
 */
public final class JobHandlerRegistry {

    private final ConcurrentMap<String, JobHandler> handlers = new ConcurrentHashMap<>();

    public void register(String jobType, JobHandler handler) {
        if (jobType == null || jobType.isBlank()) {
            throw new IllegalArgumentException("jobType must not be null or blank");
        }
        Objects.requireNonNull(handler, "handler must not be null");
        handlers.put(jobType.trim(), handler);
    }

    public Optional<JobHandler> find(String jobType) {
        if (jobType == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(handlers.get(jobType.trim()));
    }

    public boolean unregister(String jobType) {
        if (jobType == null) {
            return false;
        }
        return handlers.remove(jobType.trim()) != null;
    }

    public Set<String> registeredJobTypes() {
        return Set.copyOf(handlers.keySet());
    }
}
