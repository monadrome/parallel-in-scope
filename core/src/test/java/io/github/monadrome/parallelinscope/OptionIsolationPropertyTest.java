package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

class OptionIsolationPropertyTest {
    private static final ScopeLocal<String> KEY = ScopeLocal.named("key");

    @Test
    void independentEditsCommuteAndPreserveEarlierBatchOptions() {
        for (Duration timeout : new Duration[] {null, Duration.ofNanos(1), Duration.ofSeconds(Long.MAX_VALUE)}) {
            var base = timeout == null ? BatchOptions.inheritTimeout("b") : BatchOptions.timeout("b", timeout);
            for (int width : new int[] {1, 3, Integer.MAX_VALUE}) {
                for (Duration grace : List.of(Duration.ZERO, Duration.ofNanos(2))) {
                    for (JoinPolicy policy : JoinPolicy.values()) {
                        var sized = base.parallelism(width);
                        var configured = base.closeGrace(grace).joinPolicy(policy);
                        var forward = sized.closeGrace(grace).joinPolicy(policy).binding(KEY, "bound");
                        var reverse = base.binding(KEY, "bound")
                                .joinPolicy(policy)
                                .closeGrace(grace)
                                .parallelism(width);
                        check(base, timeout, Integer.MAX_VALUE, null, JoinPolicy.FAIL_FAST, null);
                        check(sized, timeout, width, null, JoinPolicy.FAIL_FAST, null);
                        check(configured, timeout, Integer.MAX_VALUE, grace, policy, null);
                        check(forward, timeout, width, grace, policy, "bound");
                        check(reverse, timeout, width, grace, policy, "bound");
                    }
                }
            }
        }
    }

    private static void check(
            BatchOptions options,
            @Nullable Duration timeout,
            int width,
            @Nullable Duration grace,
            JoinPolicy policy,
            @Nullable String binding) {
        assertThat(options.name()).isEqualTo("b");
        assertThat(options.timeout()).isEqualTo(Optional.ofNullable(timeout));
        assertThat(options.parallelism()).isEqualTo(width);
        assertThat(options.closeGrace()).isEqualTo(Optional.ofNullable(grace));
        assertThat(options.joinPolicy()).isEqualTo(policy);
        assertThat(options.resolveContext(ResolvedBindings.EMPTY, BindingLifetime.DEFAULT)
                        .find(KEY))
                .isEqualTo(binding);
    }

    @Test
    void contextEditsKeepTheSingleTaskBudgetAndWidth() {
        for (Duration timeout : new Duration[] {null, Duration.ofSeconds(9)}) {
            var base = timeout == null ? TaskOptions.inheritTimeout() : TaskOptions.timeout(timeout);
            var isolated = base.baseContext(ScopeContext.empty().with(KEY, "base"));
            var inherited = isolated.inheritNone();
            var bound = inherited.binding(KEY, "bound");
            for (TaskOptions version : List.of(base, isolated, inherited, bound)) {
                assertThat(version.timeout()).isEqualTo(Optional.ofNullable(timeout));
                UnitSpec spec = version.spec("member");
                assertThat(spec.name()).isEqualTo("member");
                assertThat(spec.requestedParallelism()).isEqualTo(1);
                assertThat(spec.timeout()).isEqualTo(timeout);
            }
            for (boolean supplied : List.of(false, true)) {
                ResolvedBindings parent = supplied
                        ? ResolvedBindings.of(ScopeContext.empty().with(KEY, "parent"))
                        : ResolvedBindings.EMPTY;
                assertThat(base.resolveContext(parent, BindingLifetime.DEFAULT).find(KEY))
                        .isEqualTo(supplied ? "parent" : null);
                assertThat(isolated.resolveContext(parent, BindingLifetime.DEFAULT)
                                .find(KEY))
                        .isEqualTo("base");
                assertThat(inherited
                                .resolveContext(parent, BindingLifetime.DEFAULT)
                                .find(KEY))
                        .isNull();
                assertThat(bound.resolveContext(parent, BindingLifetime.DEFAULT).find(KEY))
                        .isEqualTo("bound");
            }
        }
    }

    @Test
    void eachRequestSignalCancelsOnlyItsOwnDerivedOptions() {
        for (int first : List.of(0, 1)) {
            for (int a = 0; a < 3; a++) {
                for (int b = 0; b < 3; b++) {
                    var base = BatchOptions.inheritTimeout("request");
                    var sources = List.of(SettableFuture.create(), SettableFuture.create());
                    var tokens = List.of(CancellationToken.create(), CancellationToken.create());
                    var versions = List.of(base.cancelOn(sources.get(0)), base.cancelOn(sources.get(1)));
                    var untouched = CancellationToken.create();
                    assertThat(base.admitCancellation(untouched)).isNull();
                    for (int i : List.of(0, 1))
                        assertThat(versions.get(i).admitCancellation(tokens.get(i)))
                                .isNotNull();
                    complete(sources.get(first), a);
                    assertThat(tokens.get(first).cancelledByCaller()).isTrue();
                    assertThat(tokens.get(1 - first).state()).isEqualTo(CancellationToken.State.RUNNING);
                    assertThat(sources.get(1 - first).isDone()).isFalse();
                    complete(sources.get(1 - first), b);
                    assertThat(tokens.get(1 - first).cancelledByCaller()).isTrue();
                    assertThat(untouched.state()).isEqualTo(CancellationToken.State.RUNNING);
                    assertThat(sources.get(first).isCancelled()).isEqualTo(a == 2);
                    assertThat(sources.get(1 - first).isCancelled()).isEqualTo(b == 2);
                }
            }
        }
    }

    private static void complete(SettableFuture<Object> source, int state) {
        if (state == 0) assertThat(source.set(null)).isTrue();
        else if (state == 1)
            assertThat(source.setException(new IllegalStateException())).isTrue();
        else assertThat(source.cancel(false)).isTrue();
    }

    @Test
    @SuppressWarnings("NullAway") // Include the public null guards in the boundary table.
    void timeoutAndCleanupDifferOnlyAtZero() {
        BatchOptions base = BatchOptions.inheritTimeout("b");
        for (long seconds : new long[] {Long.MIN_VALUE, -1, 0, 1, Long.MAX_VALUE}) {
            for (int nanos : new int[] {0, 1, 999999999}) {
                Duration d = Duration.ofSeconds(seconds, nanos);
                if (seconds < 0) assertThatIllegalArgumentException().isThrownBy(() -> base.closeGrace(d));
                else assertThat(base.closeGrace(d).closeGrace()).contains(d);
                if (seconds < 0 || (seconds == 0 && nanos == 0)) {
                    assertThatIllegalArgumentException().isThrownBy(() -> BatchOptions.timeout("b", d));
                    assertThatIllegalArgumentException().isThrownBy(() -> TaskOptions.timeout(d));
                } else {
                    assertThat(BatchOptions.timeout("b", d).timeout()).contains(d);
                    assertThat(TaskOptions.timeout(d).timeout()).contains(d);
                }
            }
        }
        assertThatNullPointerException().isThrownBy(() -> base.closeGrace(null));
        assertThatNullPointerException().isThrownBy(() -> BatchOptions.timeout("b", null));
        assertThatNullPointerException().isThrownBy(() -> TaskOptions.timeout(null));
    }

    @Test
    @SuppressWarnings("NullAway") // Exercise the id factory null guard.
    void lookupUsesExactLabelsAndSeparatesIdentifierKindsEvenForCollisions() {
        List<String> names = new ArrayList<>();
        for (String stem : List.of("Aa", "BB", "aa", "task", "Task")) {
            for (String suffix : List.of("", "Aa", "BB")) {
                for (String left : List.of("", " ")) {
                    for (String right : List.of("", " ")) {
                        names.add(left + stem + suffix + right);
                    }
                }
            }
        }
        Map<ParId, String> pars = new HashMap<>();
        Map<TaskId, String> tasks = new HashMap<>();
        for (String name : names) {
            pars.put(ParId.of(name), name);
            tasks.put(TaskId.unit(name), "unit-" + name);
            tasks.put(TaskId.group(name), "group-" + name);
        }
        assertThat(pars).hasSize(names.size());
        assertThat(tasks).hasSize(2 * names.size());
        for (String name : names) {
            String copy = new String(name.toCharArray());
            assertThat(pars.get(ParId.of(copy))).isEqualTo(name);
            assertThat(ParId.of(copy).value()).isEqualTo(name);
            assertThat(tasks.get(TaskId.unit(copy))).isEqualTo("unit-" + name);
            assertThat(tasks.get(TaskId.group(copy))).isEqualTo("group-" + name);
            assertThat(TaskId.unit(copy)).isNotEqualTo(TaskId.group(copy));
        }
        for (String blank : List.of("", " ", "\t\n")) {
            assertThatIllegalArgumentException().isThrownBy(() -> ParId.of(blank));
            assertThatIllegalArgumentException().isThrownBy(() -> TaskId.unit(blank));
            assertThatIllegalArgumentException().isThrownBy(() -> TaskId.group(blank));
        }
        assertThatNullPointerException().isThrownBy(() -> ParId.of(null));
    }
}
