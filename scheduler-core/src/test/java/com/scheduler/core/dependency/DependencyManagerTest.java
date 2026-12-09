package com.scheduler.core.dependency;

import com.scheduler.core.exception.CyclicDependencyException;
import com.scheduler.core.exception.InvalidDependencyException;
import com.scheduler.core.model.Job;
import com.scheduler.core.model.JobId;
import com.scheduler.core.model.JobStatus;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DependencyManagerTest {

    private static final Instant T0 = Instant.parse("2026-01-01T10:00:00Z");

    @Test
    void shouldReleaseDiamondDependentsOnlyAfterAllPrerequisitesComplete() {
        DependencyManager manager = new DependencyManager();

        Job a = Job.builder("extract", "ETL").submittedAt(T0).build();
        Job b = Job.builder("transform-users", "ETL").submittedAt(T0).addDependency(a.getId()).build();
        Job c = Job.builder("transform-orders", "ETL").submittedAt(T0).addDependency(a.getId()).build();
        Job d = Job.builder("load-warehouse", "ETL")
                .submittedAt(T0)
                .addDependency(b.getId())
                .addDependency(c.getId())
                .build();

        // Register out of order via atomic batch
        List<Job> immediatelyReady = manager.registerBatch(List.of(d, c, b, a), T0);
        assertThat(immediatelyReady).containsExactly(a);
        assertThat(a.getStatus()).isEqualTo(JobStatus.READY);
        assertThat(b.getStatus()).isEqualTo(JobStatus.WAITING);
        assertThat(c.getStatus()).isEqualTo(JobStatus.WAITING);
        assertThat(d.getStatus()).isEqualTo(JobStatus.WAITING);

        // Complete A -> B and C become READY, D stays WAITING
        a.start(T0.plusSeconds(1));
        a.complete(T0.plusSeconds(2));
        List<Job> releasedAfterA = manager.onJobCompleted(a.getId(), T0.plusSeconds(2));
        assertThat(releasedAfterA).containsExactlyInAnyOrder(b, c);
        assertThat(d.getStatus()).isEqualTo(JobStatus.WAITING);

        // Complete B -> D still WAITING for C
        b.start(T0.plusSeconds(3));
        b.complete(T0.plusSeconds(4));
        assertThat(manager.onJobCompleted(b.getId(), T0.plusSeconds(4))).isEmpty();
        assertThat(d.getStatus()).isEqualTo(JobStatus.WAITING);

        // Complete C -> D finally becomes READY
        c.start(T0.plusSeconds(3));
        c.complete(T0.plusSeconds(5));
        assertThat(manager.onJobCompleted(c.getId(), T0.plusSeconds(5))).containsExactly(d);
        assertThat(d.getStatus()).isEqualTo(JobStatus.READY);
    }

    @Test
    void batchRegistrationShouldRollbackAtomicallyOnCycleOrMissingDependency() {
        DependencyManager manager = new DependencyManager();
        Job existing = Job.builder("existing", "TASK").submittedAt(T0).build();
        manager.registerJob(existing, T0);

        JobId id1 = JobId.generate();
        JobId id2 = JobId.generate();
        Job cycle1 = Job.builder("cycle-1", "TASK").id(id1).submittedAt(T0).addDependency(id2).build();
        Job cycle2 = Job.builder("cycle-2", "TASK").id(id2).submittedAt(T0).addDependency(id1).build();

        assertThatThrownBy(() -> manager.registerBatch(List.of(cycle1, cycle2), T0))
                .isInstanceOf(CyclicDependencyException.class);
        assertThat(manager.jobCount()).isEqualTo(1);

        Job missingDep = Job.builder("broken", "TASK").submittedAt(T0).addDependency(JobId.generate()).build();
        assertThatThrownBy(() -> manager.registerBatch(List.of(missingDep), T0))
                .isInstanceOf(InvalidDependencyException.class);
        assertThat(manager.jobCount()).isEqualTo(1);
    }

    @Test
    void dependentWithFutureScheduleShouldStayWaitingUntilScheduledAtArrives() {
        DependencyManager manager = new DependencyManager();

        Job parent = Job.builder("parent", "TASK").submittedAt(T0).build();
        Job delayedChild = Job.builder("delayed-child", "TASK")
                .submittedAt(T0)
                .scheduledAt(T0.plusSeconds(60))
                .addDependency(parent.getId())
                .build();

        manager.registerJob(parent, T0);
        manager.registerJob(delayedChild, T0);

        parent.start(T0.plusSeconds(1));
        parent.complete(T0.plusSeconds(5));

        // Dependencies done at t=5s, but scheduledAt=60s -> stays WAITING
        assertThat(manager.onJobCompleted(parent.getId(), T0.plusSeconds(5))).isEmpty();
        assertThat(delayedChild.getStatus()).isEqualTo(JobStatus.WAITING);

        assertThat(manager.promoteEligibleWaitingJobs(T0.plusSeconds(59))).isEmpty();
        assertThat(manager.promoteEligibleWaitingJobs(T0.plusSeconds(60))).containsExactly(delayedChild);
        assertThat(delayedChild.getStatus()).isEqualTo(JobStatus.READY);
    }

    @Test
    void failCascadeShouldTransitivelyFailWaitingDependents() {
        DependencyManager manager = new DependencyManager(DependencyFailurePolicy.FAIL_CASCADE);

        Job root = Job.builder("root", "TASK").submittedAt(T0).build();
        Job mid = Job.builder("mid", "TASK").submittedAt(T0).addDependency(root.getId()).build();
        Job leaf = Job.builder("leaf", "TASK").submittedAt(T0).addDependency(mid.getId()).build();

        manager.registerBatch(List.of(root, mid, leaf), T0);
        root.start(T0.plusSeconds(1));
        root.fail(T0.plusSeconds(2), "Database connection timeout");

        List<Job> affected = manager.onJobFailed(root.getId(), T0.plusSeconds(2));
        assertThat(affected).containsExactlyInAnyOrder(mid, leaf);
        assertThat(mid.getStatus()).isEqualTo(JobStatus.FAILED);
        assertThat(leaf.getStatus()).isEqualTo(JobStatus.FAILED);
        assertThat(leaf.getLastError()).contains("Prerequisite job " + root.getId() + " failed");
    }

    @Test
    void cancelCascadeShouldTransitivelyCancelDependentsOnFailure() {
        DependencyManager manager = new DependencyManager(DependencyFailurePolicy.CANCEL_CASCADE);

        Job root = Job.builder("root", "TASK").submittedAt(T0).build();
        Job child = Job.builder("child", "TASK").submittedAt(T0).addDependency(root.getId()).build();
        manager.registerBatch(List.of(root, child), T0);

        root.start(T0.plusSeconds(1));
        root.fail(T0.plusSeconds(2), "Boom");

        List<Job> affected = manager.onJobFailed(root.getId(), T0.plusSeconds(2));
        assertThat(affected).containsExactly(child);
        assertThat(child.getStatus()).isEqualTo(JobStatus.CANCELLED);
    }

    @Test
    void keepWaitingPolicyShouldAllowManualRetryToResumeDownstreamJobs() {
        DependencyManager manager = new DependencyManager(DependencyFailurePolicy.KEEP_WAITING);

        Job root = Job.builder("root", "TASK").submittedAt(T0).build();
        Job child = Job.builder("child", "TASK").submittedAt(T0).addDependency(root.getId()).build();
        manager.registerBatch(List.of(root, child), T0);

        root.start(T0.plusSeconds(1));
        root.fail(T0.plusSeconds(2), "Transient error");
        assertThat(manager.onJobFailed(root.getId(), T0.plusSeconds(2))).isEmpty();
        assertThat(child.getStatus()).isEqualTo(JobStatus.WAITING);

        // Operator retries root and it succeeds
        root.manualRetry(T0.plusSeconds(5), true, "Retry");
        root.start(T0.plusSeconds(6));
        root.complete(T0.plusSeconds(7));

        assertThat(manager.onJobCompleted(root.getId(), T0.plusSeconds(7))).containsExactly(child);
        assertThat(child.getStatus()).isEqualTo(JobStatus.READY);

        // If a prerequisite is cancelled (terminal), dependents are always cancelled
        Job anotherRoot = Job.builder("root-2", "TASK").submittedAt(T0).build();
        Job anotherChild = Job.builder("child-2", "TASK").submittedAt(T0).addDependency(anotherRoot.getId()).build();
        manager.registerBatch(List.of(anotherRoot, anotherChild), T0);

        anotherRoot.cancel(T0.plusSeconds(10), "Cancelled by user");
        assertThat(manager.onJobCancelled(anotherRoot.getId(), T0.plusSeconds(10))).containsExactly(anotherChild);
        assertThat(anotherChild.getStatus()).isEqualTo(JobStatus.CANCELLED);
    }
}
