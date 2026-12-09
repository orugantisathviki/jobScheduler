package com.scheduler.core.lifecycle;

import com.scheduler.core.exception.InvalidStateTransitionException;
import com.scheduler.core.model.JobId;
import com.scheduler.core.model.JobStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JobStateMachineTest {

    private static final Map<JobStatus, Set<JobStatus>> EXPECTED_TRANSITIONS = new EnumMap<>(JobStatus.class);

    static {
        EXPECTED_TRANSITIONS.put(JobStatus.CREATED, EnumSet.of(JobStatus.WAITING, JobStatus.READY, JobStatus.CANCELLED));
        EXPECTED_TRANSITIONS.put(JobStatus.WAITING, EnumSet.of(JobStatus.READY, JobStatus.FAILED, JobStatus.CANCELLED));
        EXPECTED_TRANSITIONS.put(JobStatus.READY, EnumSet.of(JobStatus.RUNNING, JobStatus.CANCELLED));
        EXPECTED_TRANSITIONS.put(JobStatus.RUNNING, EnumSet.of(JobStatus.COMPLETED, JobStatus.FAILED, JobStatus.WAITING, JobStatus.CANCELLED));
        EXPECTED_TRANSITIONS.put(JobStatus.FAILED, EnumSet.of(JobStatus.WAITING, JobStatus.READY, JobStatus.CANCELLED));
        EXPECTED_TRANSITIONS.put(JobStatus.COMPLETED, EnumSet.noneOf(JobStatus.class));
        EXPECTED_TRANSITIONS.put(JobStatus.CANCELLED, EnumSet.noneOf(JobStatus.class));
    }

    static Stream<Arguments> allStatePairs() {
        return Stream.of(JobStatus.values())
                .flatMap(from -> Stream.of(JobStatus.values())
                        .map(to -> Arguments.of(from, to, EXPECTED_TRANSITIONS.get(from).contains(to))));
    }

    @ParameterizedTest(name = "{0} -> {1} should be allowed={2}")
    @MethodSource("allStatePairs")
    void shouldMatchExhaustiveTransitionMatrix(JobStatus from, JobStatus to, boolean expectedAllowed) {
        assertThat(JobStateMachine.isTransitionAllowed(from, to)).isEqualTo(expectedAllowed);

        JobId jobId = JobId.generate();
        if (expectedAllowed) {
            JobStateMachine.validateTransition(jobId, from, to);
        } else {
            assertThatThrownBy(() -> JobStateMachine.validateTransition(jobId, from, to))
                    .isInstanceOf(InvalidStateTransitionException.class)
                    .satisfies(ex -> {
                        InvalidStateTransitionException ite = (InvalidStateTransitionException) ex;
                        assertThat(ite.getJobId()).isEqualTo(jobId);
                        assertThat(ite.getFromStatus()).isEqualTo(from);
                        assertThat(ite.getToStatus()).isEqualTo(to);
                    });
        }
    }

    @Test
    void terminalStatesShouldAllowNoTransitionsAndNotBeCancellable() {
        assertThat(JobStatus.COMPLETED.isTerminal()).isTrue();
        assertThat(JobStatus.COMPLETED.isCancellable()).isFalse();
        assertThat(JobStateMachine.allowedTargets(JobStatus.COMPLETED)).isEmpty();

        assertThat(JobStatus.CANCELLED.isTerminal()).isTrue();
        assertThat(JobStatus.CANCELLED.isCancellable()).isFalse();
        assertThat(JobStateMachine.allowedTargets(JobStatus.CANCELLED)).isEmpty();
    }
}
