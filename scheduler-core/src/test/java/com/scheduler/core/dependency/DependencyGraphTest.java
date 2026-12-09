package com.scheduler.core.dependency;

import com.scheduler.core.exception.CyclicDependencyException;
import com.scheduler.core.exception.InvalidDependencyException;
import com.scheduler.core.model.JobId;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DependencyGraphTest {

    @Test
    void diamondDagShouldBeValidAndTopologicallySorted() {
        DependencyGraph graph = new DependencyGraph();
        JobId a = JobId.generate();
        JobId b = JobId.generate();
        JobId c = JobId.generate();
        JobId d = JobId.generate();

        graph.addNode(a);
        graph.addNode(b);
        graph.addNode(c);
        graph.addNode(d);

        assertThat(graph.addDependency(b, a)).isTrue();
        assertThat(graph.addDependency(c, a)).isTrue();
        assertThat(graph.addDependency(d, b)).isTrue();
        assertThat(graph.addDependency(d, c)).isTrue();
        // Idempotent duplicate edge returns false
        assertThat(graph.addDependency(d, c)).isFalse();

        List<JobId> topo = graph.topologicalSort();
        assertThat(topo).hasSize(4);
        assertThat(topo.indexOf(a)).isLessThan(topo.indexOf(b));
        assertThat(topo.indexOf(a)).isLessThan(topo.indexOf(c));
        assertThat(topo.indexOf(b)).isLessThan(topo.indexOf(d));
        assertThat(topo.indexOf(c)).isLessThan(topo.indexOf(d));

        assertThat(graph.getTransitiveDependents(a)).containsExactlyInAnyOrder(b, c, d);
    }

    @Test
    void shouldDetectSelfLoopAndMultiNodeCyclesAndRollbackEdge() {
        DependencyGraph graph = new DependencyGraph();
        JobId a = JobId.generate();
        JobId b = JobId.generate();
        JobId c = JobId.generate();

        graph.addNode(a);
        graph.addNode(b);
        graph.addNode(c);

        assertThatThrownBy(() -> graph.addDependency(a, a))
                .isInstanceOf(CyclicDependencyException.class)
                .satisfies(ex -> assertThat(((CyclicDependencyException) ex).getCyclePath()).containsExactly(a, a));

        // Build A -> B -> C (B depends on A, C depends on B)
        graph.addDependency(b, a);
        graph.addDependency(c, b);

        // Attempt C -> A (A depends on C) => cycle A -> B -> C -> A
        assertThatThrownBy(() -> graph.addDependency(a, c))
                .isInstanceOf(CyclicDependencyException.class)
                .satisfies(ex -> {
                    List<JobId> cycle = ((CyclicDependencyException) ex).getCyclePath();
                    assertThat(cycle.getFirst()).isEqualTo(cycle.getLast());
                    assertThat(cycle).contains(a, b, c);
                });

        // Graph must remain acyclic after rollback
        assertThat(graph.getPrerequisites(a)).isEmpty();
        assertThat(graph.topologicalSort()).containsExactly(a, b, c);
    }

    @Test
    void shouldRejectUnknownNodesAndCleanUpOnRemove() {
        DependencyGraph graph = new DependencyGraph();
        JobId a = JobId.generate();
        JobId unknown = JobId.generate();
        graph.addNode(a);

        assertThatThrownBy(() -> graph.addDependency(a, unknown))
                .isInstanceOf(InvalidDependencyException.class);
        assertThatThrownBy(() -> graph.addDependency(unknown, a))
                .isInstanceOf(InvalidDependencyException.class);

        JobId b = JobId.generate();
        graph.addNode(b);
        graph.addDependency(b, a);
        graph.removeNode(a);

        assertThat(graph.containsNode(a)).isFalse();
        assertThat(graph.getPrerequisites(b)).isEmpty();
    }

    @Test
    void shouldHandleDeepChainWithoutStackOverflow() {
        DependencyGraph graph = new DependencyGraph();
        int depth = 10_000;
        List<JobId> chain = new ArrayList<>(depth);
        for (int i = 0; i < depth; i++) {
            JobId id = JobId.generate();
            chain.add(id);
            graph.addNode(id);
            if (i > 0) {
                graph.addDependency(id, chain.get(i - 1));
            }
        }

        graph.validateAcyclic();
        List<JobId> topo = graph.topologicalSort();
        assertThat(topo).containsExactlyElementsOf(chain);
    }
}
