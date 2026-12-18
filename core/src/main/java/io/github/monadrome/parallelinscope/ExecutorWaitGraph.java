package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Verify.verifyNotNull;

import com.google.common.base.Supplier;
import com.google.common.base.Suppliers;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSetMultimap;
import com.google.common.graph.Graph;
import com.google.common.graph.GraphBuilder;
import com.google.common.graph.Graphs;
import com.google.common.graph.ImmutableGraph;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntFunction;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Records dependencies between registered executor objects at nested admission. Each successful
 * update publishes all of one admission's new edges together. Only readers analyze cycles.
 */
final class ExecutorWaitGraph {
    private static final Logger LOGGER = LoggerFactory.getLogger(ExecutorWaitGraph.class);

    private final ImmutableSetMultimap<ExecutorIdentity, ParId> aliases;
    private final Announcements announcements;
    private final AtomicReference<Version> current;

    ExecutorWaitGraph(ImmutableSetMultimap<ExecutorIdentity, ParId> aliases, Announcements announcements) {
        this.aliases = checkNotNull(aliases, "aliases cannot be null");
        this.announcements = checkNotNull(announcements, "announcements cannot be null");
        current = new AtomicReference<>(new Version(ImmutableSetMultimap.of()));
    }

    /** A reader may finish analyzing an old version after another admission publishes a new one. */
    private final class Version {
        final ImmutableSetMultimap<ExecutorIdentity, ExecutorIdentity> edges;
        final Supplier<ExecutorWaitReport> report;

        Version(ImmutableSetMultimap<ExecutorIdentity, ExecutorIdentity> edges) {
            this.edges = edges;
            this.report = Suppliers.memoize(() -> analyze(edges));
        }
    }

    /** Records a nested batch, race or single task. A top-level call has no source. */
    void record(@Nullable ExecutorIdentity from, @Nullable ExecutorIdentity to) {
        record(from, to, null);
    }

    /** Records a batch and its optional terminal combine as peers of the same caller. */
    void record(@Nullable ExecutorIdentity from, @Nullable ExecutorIdentity batch, @Nullable ExecutorIdentity combine) {
        if (from == null || !aliases.containsKey(from)) {
            return;
        }
        // Keep repeated admissions on a single immutable read, without constructing a target list.
        Version version = verifyNotNull(current.get());
        if (missing(version, from, batch) || missing(version, from, combine)) {
            record(from, 2, index -> index == 0 ? batch : combine);
        }
    }

    private boolean missing(Version version, ExecutorIdentity from, @Nullable ExecutorIdentity to) {
        return to != null && aliases.containsKey(to) && !version.edges.containsEntry(from, to);
    }

    /**
     * For a registered caller, reads indices from zero (inclusive) to {@code count} (exclusive)
     * before publishing any dependency. Null targets (such as undeclared producers) and
     * unregistered executors contribute no edge. If a read throws a runtime exception, the
     * admission contributes nothing and the failure is reported asynchronously, best effort.
     */
    void record(@Nullable ExecutorIdentity from, int count, IntFunction<@Nullable ExecutorIdentity> targetAt) {
        if (from == null || !aliases.containsKey(from)) {
            return;
        }
        try {
            Version version = verifyNotNull(current.get());
            Set<ExecutorIdentity> candidateTargets = null;
            for (int index = 0; index < count; index++) {
                ExecutorIdentity target = targetAt.apply(index);
                if (target != null && missing(version, from, target)) {
                    if (candidateTargets == null) {
                        candidateTargets = new LinkedHashSet<>();
                    }
                    candidateTargets.add(target);
                }
            }
            if (candidateTargets != null) {
                install(version, from, candidateTargets);
            }
        } catch (RuntimeException failure) {
            announcements.deliver(() -> LOGGER.warn("Recording an executor dependency failed", failure));
        }
    }

    private void install(Version version, ExecutorIdentity from, Set<ExecutorIdentity> candidateTargets) {
        // Edges only accumulate. A failed CAS can make a candidate redundant but never
        // invalidate the targets already read, so retries need no access to the submitting group.
        while (!version.edges.get(from).containsAll(candidateTargets)) {
            ImmutableSetMultimap<ExecutorIdentity, ExecutorIdentity> next =
                    ImmutableSetMultimap.<ExecutorIdentity, ExecutorIdentity>builder()
                            .putAll(version.edges)
                            .putAll(from, candidateTargets)
                            .build();
            if (current.compareAndSet(version, new Version(next))) {
                return;
            }
            version = verifyNotNull(current.get());
        }
    }

    /** Returns both views of one immutable version, shared by readers until the next update. */
    ExecutorWaitReport report() {
        Version version = verifyNotNull(current.get());
        return verifyNotNull(version.report.get());
    }

    private ExecutorWaitReport analyze(ImmutableSetMultimap<ExecutorIdentity, ExecutorIdentity> edges) {
        ImmutableList.Builder<ExecutorWaitReport.Dependency> dependencies = ImmutableList.builder();
        for (Map.Entry<ExecutorIdentity, ExecutorIdentity> edge : edges.entries()) {
            dependencies.add(
                    new ExecutorWaitReport.Dependency(aliases.get(edge.getKey()), aliases.get(edge.getValue())));
        }
        return new ExecutorWaitReport(dependencies.build(), cyclicComponents(edges));
    }

    private ImmutableList<ImmutableSet<ParId>> labels(List<ExecutorIdentity> nodes) {
        ImmutableList.Builder<ImmutableSet<ParId>> result = ImmutableList.builder();
        for (ExecutorIdentity node : nodes) {
            result.add(aliases.get(node));
        }
        return result.build();
    }

    /**
     * The shortest cycle through the first member, restricted to the component. A lone member is
     * its own self-loop; a larger component skips the first member's self-loop so the cycle shows
     * the dependencies between distinct members.
     */
    private static List<ExecutorIdentity> cycleThrough(List<ExecutorIdentity> members, Graph<ExecutorIdentity> graph) {
        ExecutorIdentity start = members.get(0);
        if (members.size() == 1) {
            return ImmutableList.of(start);
        }
        Set<ExecutorIdentity> inside = ImmutableSet.copyOf(members);
        Map<ExecutorIdentity, ExecutorIdentity> parents = new HashMap<>();
        ArrayDeque<ExecutorIdentity> frontier = new ArrayDeque<>();
        frontier.add(start);
        while (!frontier.isEmpty()) {
            ExecutorIdentity node = frontier.remove();
            for (ExecutorIdentity next : graph.successors(node)) {
                if (!inside.contains(next) || (node.equals(start) && next.equals(start))) {
                    continue;
                }
                if (next.equals(start)) {
                    List<ExecutorIdentity> path = new ArrayList<>();
                    for (ExecutorIdentity step = node; step != null; step = parents.get(step)) {
                        path.add(0, step);
                    }
                    return ImmutableList.copyOf(path);
                }
                if (!parents.containsKey(next)) {
                    parents.put(next, node);
                    frontier.add(next);
                }
            }
        }
        throw new AssertionError("strongly connected component without a cycle through " + start);
    }

    /**
     * The cyclic strongly connected components of {@code waits}, ordered by the registration order
     * of their first member. Two executors share a component exactly when each reaches the other; a
     * lone executor is cyclic only through a self-loop.
     */
    private ImmutableList<ExecutorWaitReport.Component> cyclicComponents(
            ImmutableSetMultimap<ExecutorIdentity, ExecutorIdentity> waits) {
        ImmutableGraph<ExecutorIdentity> graph = graphOf(waits);
        List<ExecutorIdentity> nodes = new ArrayList<>(aliases.keySet());
        nodes.retainAll(graph.nodes());
        // Compute reachability once per node for all mutual-reachability checks.
        Map<ExecutorIdentity, Set<ExecutorIdentity>> reach = reachabilityByNode(graph);
        Set<ExecutorIdentity> assigned = new HashSet<>();
        ImmutableList.Builder<ExecutorWaitReport.Component> components = ImmutableList.builder();
        for (ExecutorIdentity node : nodes) {
            if (assigned.contains(node)) {
                continue;
            }
            List<ExecutorIdentity> members = mutuallyReachableMembers(node, nodes, reach);
            assigned.addAll(members);
            if (members.size() > 1 || graph.hasEdgeConnecting(node, node)) {
                components.add(new ExecutorWaitReport.Component(labels(members), labels(cycleThrough(members, graph))));
            }
        }
        return components.build();
    }

    /** Builds the directed executor graph, retaining self-loops used by the report contract. */
    private static ImmutableGraph<ExecutorIdentity> graphOf(
            ImmutableSetMultimap<ExecutorIdentity, ExecutorIdentity> waits) {
        ImmutableGraph.Builder<ExecutorIdentity> builder =
                GraphBuilder.directed().allowsSelfLoops(true).<ExecutorIdentity>immutable();
        for (Map.Entry<ExecutorIdentity, ExecutorIdentity> edge : waits.entries()) {
            builder.putEdge(edge.getKey(), edge.getValue());
        }
        return builder.build();
    }

    /** Computes each node's reachable set once for the component grouping pass. */
    private static Map<ExecutorIdentity, Set<ExecutorIdentity>> reachabilityByNode(
            ImmutableGraph<ExecutorIdentity> graph) {
        Map<ExecutorIdentity, Set<ExecutorIdentity>> reach = new HashMap<>();
        for (ExecutorIdentity node : graph.nodes()) {
            reach.put(node, Graphs.reachableNodes(graph, node));
        }
        return reach;
    }

    /** Returns every node reachable from {@code node} that can also reach it. */
    private static List<ExecutorIdentity> mutuallyReachableMembers(
            ExecutorIdentity node, List<ExecutorIdentity> nodes, Map<ExecutorIdentity, Set<ExecutorIdentity>> reach) {
        List<ExecutorIdentity> members = new ArrayList<>();
        for (ExecutorIdentity other : nodes) {
            if (verifyNotNull(reach.get(node)).contains(other)
                    && verifyNotNull(reach.get(other)).contains(node)) {
                members.add(other);
            }
        }
        return members;
    }
}
