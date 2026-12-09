package com.scheduler.core.exception;

import com.scheduler.core.model.JobId;

import java.util.List;
import java.util.stream.Collectors;

/**
 * Thrown when adding a dependency or batch of jobs would introduce a cycle
 * into the job dependency directed acyclic graph (DAG).
 */
public class CyclicDependencyException extends InvalidDependencyException {

    private final List<JobId> cyclePath;

    public CyclicDependencyException(List<JobId> cyclePath) {
        super("Circular job dependency detected: " + formatCycle(cyclePath));
        this.cyclePath = List.copyOf(cyclePath);
    }

    public List<JobId> getCyclePath() {
        return cyclePath;
    }

    private static String formatCycle(List<JobId> path) {
        if (path == null || path.isEmpty()) {
            return "<empty>";
        }
        return path.stream().map(JobId::toString).collect(Collectors.joining(" -> "));
    }
}
