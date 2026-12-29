package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.monadrome.parallelinscope.ParRuntimeStats.Kind;
import io.github.monadrome.parallelinscope.ScopeLifecycleMetrics.Path;
import io.github.monadrome.parallelinscope.ScopeLifecycleMetrics.WaitOutcome;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ScopeExitOrderPropertyTest {
    @Test
    void lateExitAtFreezeCannotRewriteEitherCleanupOutcome() {
        for (boolean measured : List.of(false, true)) {
            for (boolean exited : List.of(false, true)) {
                for (boolean published : List.of(false, true)) {
                    checkExit(measured, exited, published);
                }
            }
        }
    }

    private static void checkExit(boolean measured, boolean exited, boolean published) {
        var trace = new ArrayList<String>();
        var bindings = new BindingLifetime();
        var tracker = ExecutionExitTracker.create(exited ? 0 : 1);
        var builder = ParRuntime.builder().announcements(message -> trace.add("warn closed=" + bindings.closed()));
        if (measured) builder.recordScopeLifecycleMetrics();
        try (var runtime = builder.build()) {
            var scope = new AbstractScope<Integer, Integer>(runtime, "flow", Kind.BATCH) {
                @Override
                ScopeExit<Integer, Integer> start(ParRuntime.Admission admission) {
                    trace.add("start " + runtime.snapshot().activeAdmissions());
                    return new ScopeExit<>(
                            "flow",
                            null,
                            Duration.ZERO,
                            tracker,
                            bindings,
                            () -> {
                                trace.add("decide " + runtime.snapshot().activeAdmissions());
                                return 42;
                            },
                            (budget, start) -> {
                                trace.add("cleanup " + budget);
                                return published;
                            },
                            value -> {
                                trace.add("freeze closed=" + bindings.closed());
                                if (!exited) tracker.release();
                                return value;
                            });
                }
            };
            int result = scope.run(
                    (counts, value, timing) -> trace.add("record closed=" + bindings.closed() + " result=" + value));
            assertThat(result).isEqualTo(42);
            assertThat(bindings.closed()).isTrue();
            assertThat(tracker.isDone()).isTrue();
            List<String> expected = new ArrayList<>(List.of("start 1", "decide 0", "cleanup 0", "freeze closed=false"));
            if (!exited || !published) expected.add("warn closed=true");
            if (measured) expected.add("record closed=true result=42");
            assertThat(trace)
                    .as("measured=%s exited=%s published=%s", measured, exited, published)
                    .isEqualTo(expected);
            if (!measured) return;
            var metrics = runtime.scopeLifecycleMetrics().scope(Kind.BATCH);
            WaitOutcome outcome = exited
                    ? (published ? WaitOutcome.CONFIRMED : WaitOutcome.PUBLICATION_UNCONFIRMED)
                    : (published ? WaitOutcome.EXIT_UNCONFIRMED : WaitOutcome.BOTH_UNCONFIRMED);
            for (var candidate : WaitOutcome.values()) {
                assertThat(metrics.cleanupWaits(Path.NORMAL, candidate)).isEqualTo(outcome == candidate ? 1 : 0);
                assertThat(metrics.cleanupWaits(Path.RECOVERY, candidate)).isZero();
            }
        }
    }

    private enum FailurePoint {
        DECISION,
        CLEANUP,
        FREEZE
    }

    @Test
    void aThrownStageRevokesOnlyOwnedBindingsAndNeverRecordsAResult() {
        for (FailurePoint stage : FailurePoint.values()) {
            for (boolean revoke : List.of(false, true)) {
                var options = BatchOptions.inheritTimeout("flow");
                var bindings = (revoke ? options.revokeBindingsOnClose() : options).openBindings();
                var failure = new IllegalStateException(stage.name());
                List<String> events = new ArrayList<>();
                try (var runtime = ParRuntime.builder().recordTimings().build()) {
                    var scope = new AbstractScope<Integer, Integer>(runtime, "flow", Kind.BATCH) {
                        @Override
                        ScopeExit<Integer, Integer> start(ParRuntime.Admission admission) {
                            return new ScopeExit<>(
                                    "flow",
                                    null,
                                    Duration.ZERO,
                                    ExecutionExitTracker.empty(),
                                    bindings,
                                    () -> {
                                        events.add("decision");
                                        if (stage == FailurePoint.DECISION) throw failure;
                                        return 1;
                                    },
                                    (budget, start) -> {
                                        events.add("cleanup");
                                        if (stage == FailurePoint.CLEANUP) throw failure;
                                        return true;
                                    },
                                    value -> {
                                        events.add("freeze");
                                        throw failure;
                                    });
                        }
                    };
                    assertThatThrownBy(() -> scope.run((counts, result, timing) -> events.add("record")))
                            .isSameAs(failure);
                    assertThat(bindings.closed()).isEqualTo(revoke);
                    assertThat(events)
                            .as("stage=%s", stage)
                            .isEqualTo(
                                    stage == FailurePoint.FREEZE
                                            ? List.of("decision", "cleanup", "freeze")
                                            : List.of("decision", "cleanup"));
                    assertThat(runtime.stats().completedScopes()).isZero();
                }
            }
        }
    }
}
