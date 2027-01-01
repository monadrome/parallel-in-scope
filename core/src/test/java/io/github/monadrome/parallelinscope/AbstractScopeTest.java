package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class AbstractScopeTest {
    @Test
    void onlyStartupHoldsAdmissionAndRecordingSeesRevokedBindings() {
        List<String> calls = new ArrayList<>();
        BindingLifetime bindings = new BindingLifetime();
        List<Runnable> warnings = new ArrayList<>();
        try (ParRuntime runtime = ParRuntime.builder()
                .recordTimings()
                .announcements(warnings::add)
                .build()) {
            AbstractScope<Integer, String> scope =
                    new AbstractScope<Integer, String>(runtime, "test", ParRuntimeStats.Kind.GROUP) {
                        @Override
                        ScopeExit<Integer, String> start(ParRuntime.Admission admission) {
                            calls.add("start");
                            assertThat(runtime.snapshot().activeAdmissions()).isOne();
                            return new ScopeExit<>(
                                    "test",
                                    null,
                                    Duration.ZERO,
                                    ExecutionExitTracker.empty(),
                                    bindings,
                                    () -> {
                                        calls.add("decision");
                                        assertThat(runtime.snapshot().activeAdmissions())
                                                .isZero();
                                        return 17;
                                    },
                                    (budget, start) -> {
                                        calls.add("release");
                                        assertThat(budget).isZero();
                                        assertThat(bindings.closed()).isFalse();
                                        return true;
                                    },
                                    decision -> {
                                        calls.add("freeze");
                                        assertThat(bindings.closed()).isFalse();
                                        return "result " + decision;
                                    });
                        }
                    };
            assertThat(calls).isEmpty();
            List<Runnable> checks = new ArrayList<>();
            String result = scope.run((counts, value, timing) -> {
                calls.add("record");
                boolean revoked = bindings.closed();
                checks.add(() -> {
                    assertThat(revoked).isTrue();
                    assertThat(timing).isNotNull();
                    assertThat(value).isEqualTo("result 17");
                });
            });
            assertThat(checks).hasSize(1);
            checks.get(0).run();
            assertThat(result).isEqualTo("result 17");
            assertThat(warnings).isEmpty();
            assertThat(calls).containsExactly("start", "decision", "release", "freeze", "record");
        }
    }

    @Test
    void startupFailureRetiresTheAdmittedPrefixBeforeDiscardingInputs() throws Exception {
        List<String> calls = new ArrayList<>();
        IllegalStateException startup = new IllegalStateException("start");
        AssertionError previous = new AssertionError("caller-owned failure");
        startup.addSuppressed(previous);
        AssertionError cleanup = new AssertionError("cleanup");
        UnsupportedOperationException discard = new UnsupportedOperationException("discard");
        try (ParRuntime runtime = ParRuntime.builder().recordStats().build();
                var log = new FailureLog(ParRuntime.class)) {
            AbstractScope<Void, Void> scope =
                    new AbstractScope<Void, Void>(runtime, "test", ParRuntimeStats.Kind.GROUP) {
                        @Override
                        ScopeExit<Void, Void> start(ParRuntime.Admission admission) {
                            admission.afterFailure(() -> {
                                calls.add("prefix " + runtime.snapshot().activeAdmissions());
                                throw cleanup;
                            });
                            throw startup;
                        }

                        @Override
                        void abort(ParRuntime.Admission admission) {
                            calls.add("inputs");
                            throw discard;
                        }
                    };
            var thrown = CancellationFailureProbe.whileLocked(
                    startup,
                    () -> assertThrows(
                            IllegalStateException.class,
                            () -> scope.run((counts, result, timing) -> calls.add("record"))));
            assertThat(thrown).isSameAs(startup);
            assertThat(calls).containsExactly("prefix 0", "inputs");
            assertThat(startup.getSuppressed()).containsExactly(previous);
            assertThat(log.messages())
                    .containsExactly(
                            "Scope cleanup failed with java.lang.AssertionError",
                            "Scope cleanup failed with java.lang.UnsupportedOperationException");
        }
    }

    @Test
    void brokenDecisionStillReleasesAndPreservesTheOriginalFailure() {
        BindingLifetime bindings = new BindingLifetime();
        AssertionError decisionFailure = new AssertionError("decision");
        AssertionError releaseFailure = new AssertionError("release");
        ScopeExit<Void, Void> exit = new ScopeExit<>(
                "broken",
                null,
                Duration.ZERO,
                ExecutionExitTracker.empty(),
                bindings,
                () -> {
                    throw decisionFailure;
                },
                (budget, start) -> {
                    throw releaseFailure;
                },
                decision -> {
                    throw new AssertionError("unexpected freeze");
                });
        try (var log = new FailureLog(ParRuntime.class)) {
            assertThatThrownBy(() -> exit.finish(null)).isSameAs(decisionFailure);
            assertThat(log.messages()).containsExactly("Scope cleanup failed with java.lang.AssertionError");
        }
        assertThat(bindings.closed()).isTrue();
        assertThat(decisionFailure.getSuppressed()).isEmpty();
    }

    @Test
    void freezeFailureRevokesBindingsWithoutRepeatingRelease() {
        List<String> calls = new ArrayList<>();
        BindingLifetime bindings = new BindingLifetime();
        AssertionError failure = new AssertionError("freeze");
        ScopeExit<Integer, String> exit = new ScopeExit<>(
                "broken",
                null,
                Duration.ZERO,
                ExecutionExitTracker.empty(),
                bindings,
                () -> 1,
                (budget, start) -> {
                    calls.add("release");
                    return true;
                },
                decision -> {
                    throw failure;
                });
        assertThatThrownBy(() -> exit.finish(null)).isSameAs(failure);
        assertThat(bindings.closed()).isTrue();
        assertThat(calls).containsExactly("release");
    }
}
