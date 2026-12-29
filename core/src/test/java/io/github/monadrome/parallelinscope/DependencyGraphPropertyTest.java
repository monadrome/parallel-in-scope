package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.collect.ImmutableSetMultimap;
import com.google.common.util.concurrent.MoreExecutors;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Checks the edge and cycle views together against reachability in the input graph. */
class DependencyGraphPropertyTest {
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
}
