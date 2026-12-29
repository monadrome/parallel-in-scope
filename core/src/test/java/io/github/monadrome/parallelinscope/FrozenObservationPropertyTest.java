package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.collect.ImmutableMap;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class FrozenObservationPropertyTest {
    @Test
    void cancellationAttemptsOnTheViewNeverDecideTheSource() throws Exception {
        for (int outcome = 0; outcome < 3; outcome++) {
            for (boolean interrupt : List.of(false, true)) {
                var source = SettableFuture.create();
                var view = TaskObservation.readOnly(source);
                assertThat(view.cancel(interrupt)).isFalse();
                assertThat(source.isDone()).isFalse();
                assertThat(view.isDone()).isFalse();
                Object value = new Object();
                var error = new IllegalStateException();
                if (outcome == 0) source.set(value);
                else if (outcome == 1) source.setException(error);
                else source.cancel(false);
                assertThat(view.cancel(!interrupt)).isFalse();
                assertThat(view.isDone()).isTrue();
                assertThat(view.isCancelled()).isEqualTo(outcome == 2);
                if (outcome == 0) assertThat(Futures.getDone(view)).isSameAs(value);
                else if (outcome == 1)
                    assertThatThrownBy(() -> Futures.getDone(view))
                            .isInstanceOf(ExecutionException.class)
                            .hasCauseReference(error);
                else assertThatThrownBy(() -> Futures.getDone(view)).isInstanceOf(CancellationException.class);
            }
        }
    }

    @Test
    void brokenSnapshotTerminatesOnlyTheObservation() throws Exception {
        for (Throwable failure : List.of(new IllegalStateException("snapshot"), new AssertionError("snapshot"))) {
            for (int outcome = 0; outcome < 3; outcome++) {
                AtomicInteger calls = new AtomicInteger();
                var settle = SettableFuture.create();
                var view = TaskObservation.of(
                                () -> {
                                    calls.incrementAndGet();
                                    if (failure instanceof RuntimeException) throw (RuntimeException) failure;
                                    throw (Error) failure;
                                },
                                settle)
                        .view();
                assertThat(view.isDone()).isFalse();
                var original = new IllegalArgumentException("source");
                if (outcome == 0) settle.set("value");
                else if (outcome == 1) settle.setException(original);
                else settle.cancel(false);
                assertThat(calls).hasValue(1);
                assertThat(view.isDone()).isTrue();
                assertThatThrownBy(() -> Futures.getDone(view))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseReference(failure);
                if (outcome == 0) assertThat(Futures.getDone(settle)).isEqualTo("value");
                else if (outcome == 1)
                    assertThatThrownBy(() -> Futures.getDone(settle)).hasCauseReference(original);
                else assertThat(settle.isCancelled()).isTrue();
            }
        }
    }

    @Test
    void publicationFreezesReadinessAndReplacesOnlyTheOutcome() {
        var unit = TaskId.unit("run");
        List<ImmediateResult<Integer>> results = List.of(
                ImmediateResult.succeeded(8),
                ImmediateResult.succeeded(null),
                ImmediateResult.failed(FailureCause.userCodeFailure(new IllegalStateException())),
                ImmediateResult.cancelled(CancellationReason.cancelledByCaller("b"), new CancellationException()));
        for (var result : results) {
            for (Long handoff : new Long[] {null, -1L}) {
                var timing = TaskExitObservation.snapshot(
                        "t", unit, 2, -2, handoff, 0, 7, TaskTermination.success(4), 4, null);
                for (boolean ready : List.of(false, true)) {
                    var source = SettableFuture.<TaskExitObservation<Integer>>create();
                    if (ready) source.set(timing);
                    var frozen = ScopeExit.published(source, result, "observation failed");
                    if (!ready) {
                        source.set(timing);
                        assertThat(frozen).isNull();
                        continue;
                    }
                    assertThat(frozen).isNotNull();
                    for (var sample : List.of(frozen, TaskExitObservation.withResult(frozen, result))) {
                        assertThat(sample.unitId()).isSameAs(unit);
                        assertThat(sample.groupId()).isNull();
                        assertThat(sample.taskName()).isEqualTo("t");
                        assertThat(sample.taskIndex()).isEqualTo(2);
                        assertThat(sample.submitTimeNanos()).isEqualTo(-2);
                        assertThat(sample.handoffTimeNanos()).isEqualTo(handoff);
                        assertThat(sample.startTimeNanos()).isZero();
                        assertThat(sample.endTimeNanos()).isEqualTo(7);
                        assertThat(sample.termination()).isSameAs(result.termination());
                        assertThat(sample.result())
                                .isSameAs(result.termination().value());
                        assertThat(sample.failure()).isSameAs(result.throwable());
                    }
                    assertThat(timing.result()).isEqualTo(4);
                }
            }
        }
    }

    @Test
    void durationSegmentsSurviveNegativeAndCoincidentClockReadings() {
        for (long submit : new long[] {Long.MIN_VALUE, -8, -1, 0, 1, Long.MAX_VALUE - 16}) {
            for (long wait : new long[] {0, 1, 8}) {
                for (long run : new long[] {0, 1, 8}) {
                    long start = submit + wait;
                    long end = start + run;
                    boolean absent = start == 0 && end == 0;
                    var observation = TaskExitObservation.snapshot(
                            "task", TaskId.unit("unit"), 0, submit, start, end, TaskTermination.success(1), 1, null);
                    assertThat(observation.neverStarted())
                            .as("submit=%s, wait=%s, run=%s", submit, wait, run)
                            .isEqualTo(absent);
                    assertThat(observation.waitTime()).isEqualTo(Duration.ofNanos(absent ? 0 : wait));
                    assertThat(observation.executionTime()).isEqualTo(Duration.ofNanos(run));
                    assertThat(observation.totalTime()).isEqualTo(Duration.ofNanos(absent ? 0 : wait + run));
                }
            }
        }
    }

    @Test
    void groupPayloadAndLogicalOutcomeRemainSeparate() {
        for (int run = 0; run < 3; run++) {
            var id = TaskId.group("run-" + run);
            var failure = FailureCause.userCodeFailure(new Exception());
            var cancellation = CancellationReason.cancelledByCaller("g");
            for (var scope : List.of(
                    ScopeTermination.succeeded(),
                    ScopeTermination.failed(failure, "member"),
                    ScopeTermination.cancelled(cancellation))) {
                var report = new TaskGroupReport(id, "g", run - 1, run + 2, 10, ImmutableMap.of(), null, scope);
                var summary = TaskExitObservation.groupSummary(report);
                assertThat(summary.groupId()).isSameAs(id);
                assertThat(summary.unitId()).isNull();
                assertThat(summary.taskName()).isEqualTo("g");
                assertThat(summary.submitTimeNanos()).isEqualTo(run - 1);
                assertThat(summary.startTimeNanos()).isEqualTo(run - 1);
                assertThat(summary.endTimeNanos()).isEqualTo(run + 2);
                assertThat(summary.result()).isSameAs(report);
                assertThat(summary.successful()).isEqualTo(scope.successful());
                assertThat(summary.termination().value()).isSameAs(scope.successful() ? report : null);
                assertThat(summary.termination().failureCause()).isSameAs(scope.failureCause());
                assertThat(summary.termination().cancellationReason()).isSameAs(scope.cancellationReason());
                assertThat(summary.failure()).isSameAs(scope.failure());
            }
        }
    }
}
