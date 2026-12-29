package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.google.common.collect.ImmutableSetMultimap;
import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.ExecutorService;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Properties of {@code design/task-graph.md}. */
class TaskGraphPropertyTest {
    @Test
    @SuppressWarnings("NullAway") // Exercise the id factory null guard.
    void executorLookupPreservesExactLabelsEvenForHashCollisions() {
        List<String> names = IdentifierLabels.valid();
        Map<ParId, String> entries = new HashMap<>();
        try (RuntimeAdmissionFixture fixture = new RuntimeAdmissionFixture()) {
            ParRuntime.Builder builder = ParRuntime.builder();
            for (String name : names) {
                ParId id = ParId.of(name);
                entries.put(id, name);
                builder.register(id, fixture.direct);
            }
            try (ParRuntime runtime = builder.build()) {
                assertThat(entries).hasSize(names.size());
                assertThat(runtime.pars()).hasSize(names.size());
                for (String name : names) {
                    ParId copy = ParId.of(new String(name.toCharArray()));
                    assertThat(copy.value()).isEqualTo(name);
                    assertThat(entries.get(copy)).isEqualTo(name);
                    Par entry = runtime.par(ParId.of(name));
                    assertThat(entry.id().value()).isEqualTo(name);
                    assertThat(runtime.pars().get(copy)).isSameAs(entry);
                    assertThat(runtime.find(copy)).containsSame(entry);
                }
            }
        }
        for (String blank : IdentifierLabels.blanks()) {
            assertThatIllegalArgumentException().isThrownBy(() -> ParId.of(blank));
        }
        assertThatNullPointerException().isThrownBy(() -> ParId.of(null));
    }

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final ParId CALLER = ParId.of("caller");
    private static final ParId WORKER = ParId.of("worker");
    private static final ParId TERMINAL = ParId.of("terminal");
    private static final ParId PRODUCER = ParId.of("producer");

    @Timeout(20)
    @Test
    void onlyTheStructuralCallerDependsOnTheDeclaredTargets() {
        for (boolean nested : List.of(false, true)) {
            for (boolean declare : List.of(false, true)) {
                for (boolean fail : List.of(false, true)) checkAdmission(nested, declare, fail);
            }
        }
    }

    private static void checkAdmission(boolean nested, boolean declare, boolean fail) {
        var caller = MoreExecutors.newDirectExecutorService();
        var worker = MoreExecutors.newDirectExecutorService();
        var terminal = MoreExecutors.newDirectExecutorService();
        var producer = MoreExecutors.newDirectExecutorService();
        try (var runtime = ParRuntime.builder()
                .register(CALLER, caller)
                .register(WORKER, worker)
                .register(TERMINAL, terminal)
                .register(PRODUCER, producer)
                .build()) {
            List<ParId> targets = new ArrayList<>();
            Runnable inner = () -> {
                var local = runtime.par(WORKER);
                var draft = runtime.group("group", TIMEOUT).par(TaskKey.named("member"), local, () -> {
                    if (fail) throw new IllegalStateException("member");
                    return 1;
                });
                var key = TaskKey.<Integer>named("source");
                var source = Futures.immediateFuture(3);
                var members = declare ? draft.adopt(key, runtime.par(PRODUCER), source) : draft.adopt(key, source);
                var prepared = members.combineValues(TaskKey.named("combine"), runtime.par(TERMINAL), values -> 4);
                assertThat(runtime.executorDependencyReport().dependencies()).isEmpty();
                var result = prepared.runAll();
                assertThat(result.termination().successful()).isEqualTo(!fail);
                if (nested) {
                    targets.add(WORKER);
                    targets.add(TERMINAL);
                    if (declare) targets.add(PRODUCER);
                }
            };
            if (nested)
                runtime.par(CALLER)
                        .batch("outer", TIMEOUT)
                        .map(List.of(inner), task -> {
                            task.run();
                            return 1;
                        })
                        .runAll()
                        .orThrow();
            else inner.run();
            var report = runtime.executorDependencyReport();
            runtime.close();
            assertThat(runtime.executorDependencyReport().dependencies())
                    .as("nested=%s declared=%s failure=%s", nested, declare, fail)
                    .containsExactlyElementsOf(report.dependencies());
            assertThat(report.dependencies())
                    .allSatisfy(edge -> {
                        assertThat(edge.from()).containsExactly(CALLER);
                        assertThat(edge.to()).hasSize(1);
                    })
                    .extracting(edge -> edge.to().iterator().next())
                    .containsExactlyInAnyOrderElementsOf(targets);
            assertThat(report.cyclicComponents()).isEmpty();
        } finally {
            caller.shutdownNow();
            worker.shutdownNow();
            terminal.shutdownNow();
            producer.shutdownNow();
        }
    }

    @Timeout(20)
    @Test
    void allBatchAndGroupTerminalsSelectTheWorkerEvenWhenItsBodyFails() {
        var outer = MoreExecutors.newDirectExecutorService();
        var inner = MoreExecutors.newDirectExecutorService();
        try {
            for (var terminal : PreparedStates.Terminal.values()) {
                for (boolean fail : List.of(false, true)) {
                    try (var runtime = ParRuntime.builder()
                            .register(CALLER, outer)
                            .register(WORKER, inner)
                            .build()) {
                        var result = runtime.par(CALLER)
                                .batch("outer", TIMEOUT)
                                .map(
                                        List.of(1),
                                        i -> terminal.run(
                                                runtime.par(WORKER),
                                                SettableFuture.create(),
                                                Duration.ofSeconds(1),
                                                () -> {
                                                    if (fail) throw new IllegalArgumentException("worker");
                                                    return "ok";
                                                }))
                                .runAll()
                                .valuesOrThrow();
                        assertThat(result.get(0).successful())
                                .as("terminal=%s fail=%s", terminal, fail)
                                .isEqualTo(!fail);
                        assertThat(runtime.executorDependencyReport().dependencies())
                                .singleElement()
                                .satisfies(edge -> {
                                    assertThat(edge.from()).containsExactly(CALLER);
                                    assertThat(edge.to()).containsExactly(WORKER);
                                });
                    }
                }
            }
        } finally {
            outer.shutdownNow();
            inner.shutdownNow();
        }
    }

    private final List<ExecutorIdentity> nodes = IntStream.range(0, 13)
            .mapToObj(i -> new ExecutorIdentity(MoreExecutors.newDirectExecutorService()))
            .collect(Collectors.toList());

    @AfterEach
    void closeExecutors() {
        nodes.forEach(node -> node.suppliedExecutor().shutdownNow());
    }

    @Test
    void everyGraphThroughThreeNodesMatchesTransitiveClosure() {
        for (int size = 1; size <= 3; size++) {
            for (int mask = 0; mask < (1 << (size * size)); mask++) {
                List<Integer> edges = new ArrayList<>();
                for (int bit = 0; bit < size * size; bit++) {
                    if ((mask & (1 << bit)) != 0) edges.add(bit);
                }
                checkOrders(size, edges);
            }
        }
    }

    @Test
    void sparseAndDenseGraphsPreserveCyclesUnderReordering() {
        SplittableRandom random = new SplittableRandom(0xC1C1E);
        for (int size = 4; size <= 12; size++) {
            for (int density : new int[] {10, 30, 60, 90}) {
                List<Integer> edges = new ArrayList<>();
                for (int bit = 0; bit < size * size; bit++) {
                    if (random.nextInt(100) < density) edges.add(bit);
                }
                checkOrders(size, edges);
            }
        }
    }

    private void checkOrders(int size, List<Integer> edges) {
        List<Integer> registration = IntStream.range(0, size).boxed().collect(Collectors.toList());
        check(registration, edges);
        Collections.reverse(edges);
        check(registration, edges);
        Collections.reverse(registration);
        check(registration, edges);
        Collections.reverse(edges);
        check(registration, edges);
    }

    private ExecutorDependencyGraph graph(List<Integer> registration) {
        ImmutableSetMultimap.Builder<ExecutorIdentity, ParId> aliases = ImmutableSetMultimap.builder();
        registration.forEach(i -> aliases.putAll(nodes.get(i), labels(i)));
        return new ExecutorDependencyGraph(aliases.build(), new Announcements(ignored -> {}));
    }

    private static Set<ParId> labels(int i) {
        return Set.of(ParId.of("pool-" + i), ParId.of("alias-" + i));
    }

    private void check(List<Integer> registration, List<Integer> edges) {
        int n = registration.size();
        ExecutorDependencyGraph graph = graph(registration);
        boolean[][] reachable = new boolean[n][n];
        Set<Map.Entry<Set<ParId>, Set<ParId>>> expected = new HashSet<>();
        for (int edge : edges) {
            int from = edge / n;
            int to = edge % n;
            reachable[from][to] = true;
            expected.add(Map.entry(labels(from), labels(to)));
            graph.record(nodes.get(from), nodes.get(to), nodes.get(to));
        }
        ExecutorDependencyReport report = graph.report();
        String input = "registration=" + registration + ", edges=" + edges;
        assertThat(report.dependencies())
                .as(input)
                .extracting(edge -> Map.entry((Set<ParId>) edge.from(), (Set<ParId>) edge.to()))
                .containsExactlyInAnyOrderElementsOf(expected);

        // Keep the diagonal empty until a real path leads back to the starting vertex.
        for (int k = 0; k < n; k++) {
            for (int i = 0; i < n; i++) {
                for (int j = 0; j < n; j++) {
                    reachable[i][j] |= reachable[i][k] && reachable[k][j];
                }
            }
        }
        List<List<Set<ParId>>> components = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        for (int i : registration) {
            if (seen.contains(i) || !reachable[i][i]) continue;
            List<Set<ParId>> members = new ArrayList<>();
            for (int j : registration) {
                if (reachable[i][j] && reachable[j][i]) {
                    seen.add(j);
                    members.add(labels(j));
                }
            }
            components.add(members);
        }
        assertThat(report.cyclicComponents().stream()
                        .map(ExecutorDependencyReport.Component::members)
                        .collect(Collectors.toList()))
                .as(input)
                .isEqualTo(components);
        for (ExecutorDependencyReport.Component component : report.cyclicComponents()) {
            var cycle = component.cycle();
            assertThat(cycle).as(input).isNotEmpty().isSubsetOf(component.members());
            if (component.members().size() > 1)
                assertThat(new HashSet<>(cycle)).as(input).hasSizeGreaterThan(1);
            for (int i = 0; i < cycle.size(); i++) {
                assertThat(expected).as(input).contains(Map.entry(cycle.get(i), cycle.get((i + 1) % cycle.size())));
            }
        }
    }

    @Test
    void abortedAdmissionsPublishNoPrefixAndOnlyNewEdgesChangeTheSnapshot() {
        for (int failure = 0; failure < 4; failure++) {
            ExecutorDependencyGraph graph = graph(List.of(0, 1, 2, 3));
            ExecutorIdentity from = nodes.get(0);
            graph.record(nodes.get(1), from);
            ExecutorDependencyReport before = graph.report();
            int stop = failure;
            graph.record(from, 4, i -> {
                if (i == stop) throw new IllegalStateException("unavailable target " + stop);
                return nodes.get(i);
            });
            assertThat(graph.report()).as("failure=%s", failure).isSameAs(before);
            graph.record(from, 4, nodes::get);
            ExecutorDependencyReport after = graph.report();
            assertThat(after.dependencies()).hasSize(5);
            assertThat(after.cyclicComponents())
                    .singleElement()
                    .satisfies(c -> assertThat(c.members()).isEqualTo(List.of(labels(0), labels(1))));
            graph.record(from, 4, nodes::get);
            graph.record(null, from);
            graph.record(from, null, nodes.get(4));
            graph.record(nodes.get(4), from);
            assertThat(graph.report()).isSameAs(after);
            assertThat(before.dependencies()).singleElement().satisfies(edge -> {
                assertThat(edge.from()).isEqualTo(labels(1));
                assertThat(edge.to()).isEqualTo(labels(0));
            });
            assertThat(before.cyclicComponents()).isEmpty();
        }
    }

    private static final ParId SECOND = ParId.of("BB");

    @Timeout(20)
    @Test
    @SuppressWarnings("ReferenceEquality") // The expected key relation is object identity.
    void executorKeysUseReferenceIdentityWithoutCallingUserEquality() {
        try (RuntimeAdmissionFixture fixture = new RuntimeAdmissionFixture()) {
            class Hostile extends ForwardingExecutorService {
                @Override
                protected ExecutorService delegate() {
                    return fixture.direct;
                }

                @Override
                public boolean equals(Object other) {
                    throw new AssertionError("user equals");
                }

                @Override
                public int hashCode() {
                    throw new AssertionError("user hashCode");
                }
            }
            var first = new Hostile();
            var second = new Hostile();
            List<ExecutorService> inputs = List.of(first, second, first, fixture.direct, second);
            Set<ExecutorIdentity> keys = new HashSet<>();
            for (var a : inputs) {
                var key = new ExecutorIdentity(a);
                keys.add(key);
                for (var b : inputs) {
                    var other = new ExecutorIdentity(b);
                    assertThat(key.equals(other)).isEqualTo(a == b);
                    if (a == b) assertThat(key.hashCode()).isEqualTo(other.hashCode());
                }
            }
            assertThat(keys).hasSize(3);
        }
    }

    @Timeout(20)
    @Test
    void builderReuseFreezesNamesAndCountersButBorrowsTheSamePool() {
        try (RuntimeAdmissionFixture fixture = new RuntimeAdmissionFixture()) {
            for (ParId id : List.of(RuntimeAdmissionFixture.FIRST, SECOND)) {
                ParId extra = id.equals(RuntimeAdmissionFixture.FIRST) ? SECOND : RuntimeAdmissionFixture.FIRST;
                for (boolean configureFirst : List.of(false, true)) {
                    var builder = ParRuntime.builder().recordStats();
                    if (configureFirst) builder.defaultPar(id);
                    builder.register(id, fixture.direct);
                    if (!configureFirst) builder.defaultPar(id);
                    assertThatIllegalArgumentException()
                            .isThrownBy(() -> builder.register(ParId.of(id.value()), fixture.direct));
                    try (var first = builder.build();
                            var second = builder.register(extra, fixture.direct).build()) {
                        assertThat(first.pars()).containsOnlyKeys(id);
                        assertThat(second.pars()).containsOnlyKeys(id, extra);
                        assertThat(first.find(extra)).isEmpty();
                        assertThatIllegalArgumentException().isThrownBy(() -> first.par(extra));
                        assertThat(second.find(extra)).containsSame(second.par(extra));
                        assertThat(second.defaultPar()).isSameAs(second.par(id));
                        assertThat(second.par(extra).executorRuntime())
                                .isSameAs(second.par(id).executorRuntime());
                        first.defaultPar()
                                .batch("a", Duration.ofSeconds(10))
                                .map(List.of(1), i -> i)
                                .runAll()
                                .orThrow();
                        first.close();
                        assertThat(second.stats().completedScopes()).isZero();
                        for (int i = 0; i < 2; i++)
                            second.par(extra)
                                    .batch("b", Duration.ofSeconds(10))
                                    .map(List.of(1), x -> x)
                                    .runAll()
                                    .orThrow();
                        assertThat(first.stats().completedScopes()).isOne();
                        assertThat(second.stats().completedScopes()).isEqualTo(2);
                    }
                    assertThat(fixture.direct.isShutdown()).isFalse();
                }
            }
        }
    }
}
