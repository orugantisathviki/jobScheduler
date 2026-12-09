package com.scheduler.core.dependency;

import com.scheduler.core.exception.CyclicDependencyException;
import com.scheduler.core.exception.InvalidDependencyException;
import com.scheduler.core.model.JobId;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Directed Acyclic Graph (DAG) representing job execution dependencies.
 * <p>
 * Edge convention: if job {@code B} depends on prerequisite {@code A}, the directed edge
 * is {@code A -> B} ({@code A} must complete before {@code B} can execute).
 * <p>
 * Uses dual adjacency maps ({@code prerequisitesByJob} and {@code dependentsByJob}) for
 * O(deg) release checks and iterative 3-color DFS + Kahn's algorithm to avoid stack
 * overflow on deep dependency chains.
 */
public final class DependencyGraph {

    private enum VisitColor {
        UNVISITED,
        VISITING,
        VISITED
    }

    private record DfsFrame(JobId node, Iterator<JobId> dependents) {
    }

    private final Map<JobId, Set<JobId>> prerequisitesByJob = new HashMap<>();
    private final Map<JobId, Set<JobId>> dependentsByJob = new HashMap<>();

    public DependencyGraph() {
    }

    private DependencyGraph(
            Map<JobId, Set<JobId>> prerequisitesByJob,
            Map<JobId, Set<JobId>> dependentsByJob
    ) {
        prerequisitesByJob.forEach((k, v) -> this.prerequisitesByJob.put(k, new LinkedHashSet<>(v)));
        dependentsByJob.forEach((k, v) -> this.dependentsByJob.put(k, new LinkedHashSet<>(v)));
    }

    /**
     * Registers a node in the graph if not already present.
     */
    public void addNode(JobId jobId) {
        Objects.requireNonNull(jobId, "jobId must not be null");
        prerequisitesByJob.computeIfAbsent(jobId, ignored -> new LinkedHashSet<>());
        dependentsByJob.computeIfAbsent(jobId, ignored -> new LinkedHashSet<>());
    }

    public boolean containsNode(JobId jobId) {
        Objects.requireNonNull(jobId, "jobId must not be null");
        return prerequisitesByJob.containsKey(jobId);
    }

    /**
     * Adds a directed dependency edge {@code prerequisiteId -> dependentId} and validates
     * via iterative 3-color DFS that no cycle is introduced. If a cycle would be created,
     * the edge is rolled back and {@link CyclicDependencyException} is thrown.
     *
     * @return {@code true} if the edge was newly added, {@code false} if it already existed.
     */
    public boolean addDependency(JobId dependentId, JobId prerequisiteId) {
        Objects.requireNonNull(dependentId, "dependentId must not be null");
        Objects.requireNonNull(prerequisiteId, "prerequisiteId must not be null");

        if (!containsNode(dependentId)) {
            throw new InvalidDependencyException("Dependent job does not exist in graph: " + dependentId);
        }
        if (!containsNode(prerequisiteId)) {
            throw new InvalidDependencyException("Prerequisite job does not exist in graph: " + prerequisiteId);
        }
        if (dependentId.equals(prerequisiteId)) {
            throw new CyclicDependencyException(List.of(dependentId, dependentId));
        }

        Set<JobId> prerequisites = prerequisitesByJob.get(dependentId);
        if (prerequisites.contains(prerequisiteId)) {
            return false;
        }

        prerequisites.add(prerequisiteId);
        dependentsByJob.get(prerequisiteId).add(dependentId);

        try {
            detectCycleFrom(prerequisiteId);
            return true;
        } catch (CyclicDependencyException ex) {
            prerequisites.remove(prerequisiteId);
            dependentsByJob.get(prerequisiteId).remove(dependentId);
            throw ex;
        }
    }

    /**
     * Removes a node and all incident dependency edges from the graph.
     */
    public void removeNode(JobId jobId) {
        Objects.requireNonNull(jobId, "jobId must not be null");
        Set<JobId> prereqs = prerequisitesByJob.remove(jobId);
        if (prereqs != null) {
            for (JobId prereq : prereqs) {
                Set<JobId> downstream = dependentsByJob.get(prereq);
                if (downstream != null) {
                    downstream.remove(jobId);
                }
            }
        }
        Set<JobId> dependents = dependentsByJob.remove(jobId);
        if (dependents != null) {
            for (JobId dependent : dependents) {
                Set<JobId> upstream = prerequisitesByJob.get(dependent);
                if (upstream != null) {
                    upstream.remove(jobId);
                }
            }
        }
    }

    /**
     * Validates that the entire graph is acyclic using iterative 3-color DFS.
     */
    public void validateAcyclic() {
        Map<JobId, VisitColor> colors = new HashMap<>(prerequisitesByJob.size());
        for (JobId node : prerequisitesByJob.keySet()) {
            if (colors.getOrDefault(node, VisitColor.UNVISITED) == VisitColor.UNVISITED) {
                dfsDetectCycle(node, colors);
            }
        }
    }

    /**
     * Computes a deterministic topological ordering using Kahn's algorithm
     * (prerequisites always appear before their dependents).
     */
    public List<JobId> topologicalSort() {
        Map<JobId, Integer> inDegree = new HashMap<>(prerequisitesByJob.size());
        PriorityQueue<JobId> zeroInDegree = new PriorityQueue<>(Comparator.comparing(JobId::value));

        for (Map.Entry<JobId, Set<JobId>> entry : prerequisitesByJob.entrySet()) {
            int degree = entry.getValue().size();
            inDegree.put(entry.getKey(), degree);
            if (degree == 0) {
                zeroInDegree.offer(entry.getKey());
            }
        }

        List<JobId> order = new ArrayList<>(prerequisitesByJob.size());
        while (!zeroInDegree.isEmpty()) {
            JobId current = zeroInDegree.poll();
            order.add(current);
            for (JobId dependent : dependentsByJob.getOrDefault(current, Collections.emptySet())) {
                int remaining = inDegree.get(dependent) - 1;
                inDegree.put(dependent, remaining);
                if (remaining == 0) {
                    zeroInDegree.offer(dependent);
                }
            }
        }

        if (order.size() != prerequisitesByJob.size()) {
            validateAcyclic();
            throw new InvalidDependencyException("Dependency graph contains a cycle");
        }
        return Collections.unmodifiableList(order);
    }

    public Set<JobId> getPrerequisites(JobId jobId) {
        Objects.requireNonNull(jobId, "jobId must not be null");
        Set<JobId> prereqs = prerequisitesByJob.get(jobId);
        return prereqs == null ? Collections.emptySet() : Collections.unmodifiableSet(new LinkedHashSet<>(prereqs));
    }

    public Set<JobId> getDependents(JobId jobId) {
        Objects.requireNonNull(jobId, "jobId must not be null");
        Set<JobId> dependents = dependentsByJob.get(jobId);
        return dependents == null ? Collections.emptySet() : Collections.unmodifiableSet(new LinkedHashSet<>(dependents));
    }

    /**
     * Returns all transitive downstream dependents reachable from {@code jobId} in BFS order.
     */
    public List<JobId> getTransitiveDependents(JobId jobId) {
        Objects.requireNonNull(jobId, "jobId must not be null");
        if (!containsNode(jobId)) {
            return Collections.emptyList();
        }
        List<JobId> result = new ArrayList<>();
        Set<JobId> visited = new LinkedHashSet<>();
        Deque<JobId> queue = new ArrayDeque<>();

        for (JobId direct : dependentsByJob.getOrDefault(jobId, Collections.emptySet())) {
            if (visited.add(direct)) {
                queue.offer(direct);
            }
        }
        while (!queue.isEmpty()) {
            JobId current = queue.poll();
            result.add(current);
            for (JobId next : dependentsByJob.getOrDefault(current, Collections.emptySet())) {
                if (visited.add(next)) {
                    queue.offer(next);
                }
            }
        }
        return Collections.unmodifiableList(result);
    }

    public int nodeCount() {
        return prerequisitesByJob.size();
    }

    public DependencyGraph copy() {
        return new DependencyGraph(prerequisitesByJob, dependentsByJob);
    }

    private void detectCycleFrom(JobId startNode) {
        dfsDetectCycle(startNode, new HashMap<>());
    }

    private void dfsDetectCycle(JobId startNode, Map<JobId, VisitColor> colors) {
        Deque<DfsFrame> stack = new ArrayDeque<>();
        colors.put(startNode, VisitColor.VISITING);
        stack.push(new DfsFrame(startNode, dependentsByJob.getOrDefault(startNode, Collections.emptySet()).iterator()));

        while (!stack.isEmpty()) {
            DfsFrame top = stack.peek();
            if (top.dependents().hasNext()) {
                JobId next = top.dependents().next();
                VisitColor color = colors.getOrDefault(next, VisitColor.UNVISITED);
                if (color == VisitColor.VISITING) {
                    throw new CyclicDependencyException(extractCyclePath(stack, next));
                }
                if (color == VisitColor.UNVISITED) {
                    colors.put(next, VisitColor.VISITING);
                    stack.push(new DfsFrame(next, dependentsByJob.getOrDefault(next, Collections.emptySet()).iterator()));
                }
            } else {
                stack.pop();
                colors.put(top.node(), VisitColor.VISITED);
            }
        }
    }

    private List<JobId> extractCyclePath(Deque<DfsFrame> stack, JobId repeatedTarget) {
        List<JobId> reversed = new ArrayList<>();
        reversed.add(repeatedTarget);
        for (DfsFrame frame : stack) {
            reversed.add(frame.node());
            if (frame.node().equals(repeatedTarget)) {
                break;
            }
        }
        Collections.reverse(reversed);
        return reversed;
    }
}
