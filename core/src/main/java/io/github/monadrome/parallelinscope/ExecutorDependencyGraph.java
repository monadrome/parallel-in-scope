package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Verify.verifyNotNull;

import com.google.common.base.Supplier;
import com.google.common.base.Suppliers;
import com.google.common.collect.ArrayListMultimap;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSetMultimap;
import com.google.common.graph.Traverser;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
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
final class ExecutorDependencyGraph {
    // Keep existing application filters for recording failures across the graph rename.
    private static final Logger LOGGER =
            LoggerFactory.getLogger("io.github.monadrome.parallelinscope.ExecutorWaitGraph");

    private final ImmutableSetMultimap<ExecutorIdentity, ParId> aliases;
    private final Announcements announcements;
    private final AtomicReference<Version> current;

    ExecutorDependencyGraph(ImmutableSetMultimap<ExecutorIdentity, ParId> aliases, Announcements announcements) {
        this.aliases = checkNotNull(aliases, "aliases cannot be null");
        this.announcements = checkNotNull(announcements, "announcements cannot be null");
        current = new AtomicReference<>(new Version(ImmutableMap.of()));
    }

    /** A reader may finish analyzing an old version after another admission publishes a new one. */
    private final class Version {
        final ImmutableMap<ExecutorIdentity, ImmutableSet<ExecutorIdentity>> targets;
        final Supplier<ExecutorDependencyReport> report;

        Version(ImmutableMap<ExecutorIdentity, ImmutableSet<ExecutorIdentity>> targets) {
            this.targets = targets;
            this.report = Suppliers.memoize(() -> analyze(targets));
        }

        ImmutableSet<ExecutorIdentity> targetsOf(ExecutorIdentity from) {
            return targets.getOrDefault(from, ImmutableSet.of());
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
        return to != null && aliases.containsKey(to) && !version.targetsOf(from).contains(to);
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
        while (!version.targetsOf(from).containsAll(candidateTargets)) {
            // Only this caller's targets change. Share every other immutable set so a
            // submission never copies the entire graph just to add a single pair.
            ImmutableSet<ExecutorIdentity> updated = ImmutableSet.<ExecutorIdentity>builder()
                    .addAll(version.targetsOf(from))
                    .addAll(candidateTargets)
                    .build();
            ImmutableMap<ExecutorIdentity, ImmutableSet<ExecutorIdentity>> next =
                    ImmutableMap.<ExecutorIdentity, ImmutableSet<ExecutorIdentity>>builder()
                            .putAll(version.targets)
                            .put(from, updated)
                            .buildKeepingLast();
            if (current.compareAndSet(version, new Version(next))) {
                return;
            }
            version = verifyNotNull(current.get());
        }
    }

    /** Returns both views of one immutable version, shared by readers until the next update. */
    ExecutorDependencyReport report() {
        Version version = verifyNotNull(current.get());
        return verifyNotNull(version.report.get());
    }

    /** Projects a complete set of registered pairs without consulting the current version. */
    ExecutorDependencyReport analyze(ImmutableMap<ExecutorIdentity, ImmutableSet<ExecutorIdentity>> edges) {
        // Read the published adjacency sets directly. The transpose is needed only while
        // finding components, so it can be reclaimed before allocating the detached pairs.
        ImmutableList<ExecutorDependencyReport.Component> components = cyclicComponents(edges);
        ImmutableList.Builder<ExecutorDependencyReport.Dependency> dependencies = ImmutableList.builder();
        edges.forEach((from, targets) -> {
            ImmutableSet<ParId> source = aliases.get(from);
            for (ExecutorIdentity to : targets) {
                dependencies.add(new ExecutorDependencyReport.Dependency(source, aliases.get(to)));
            }
        });
        return new ExecutorDependencyReport(dependencies.build(), components);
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
    private static List<ExecutorIdentity> cycleThrough(
            List<ExecutorIdentity> members, ImmutableMap<ExecutorIdentity, ImmutableSet<ExecutorIdentity>> edges) {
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
            for (ExecutorIdentity next : edges.getOrDefault(node, ImmutableSet.of())) {
                if (!inside.contains(next) || (node.equals(start) && next.equals(start))) {
                    continue;
                }
                if (next.equals(start)) {
                    ArrayDeque<ExecutorIdentity> path = new ArrayDeque<>();
                    for (ExecutorIdentity step = node; step != null; step = parents.get(step)) {
                        path.addFirst(step);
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
     * The cyclic strongly connected components of {@code edges}, ordered by the registration order
     * of their first member. Two executors share a component exactly when each reaches the other; a
     * lone executor is cyclic only through a self-loop.
     */
    private ImmutableList<ExecutorDependencyReport.Component> cyclicComponents(
            ImmutableMap<ExecutorIdentity, ImmutableSet<ExecutorIdentity>> edges) {
        Map<ExecutorIdentity, ExecutorIdentity> roots = componentRoots(edges);
        // Neither depth-first finish order nor edge insertion order determines public ordering.
        Map<ExecutorIdentity, List<ExecutorIdentity>> groups = new LinkedHashMap<>();
        for (ExecutorIdentity node : aliases.keySet()) {
            ExecutorIdentity root = roots.get(node);
            if (root != null) {
                groups.computeIfAbsent(root, ignored -> new ArrayList<>()).add(node);
            }
        }
        ImmutableList.Builder<ExecutorDependencyReport.Component> components = ImmutableList.builder();
        for (List<ExecutorIdentity> members : groups.values()) {
            ExecutorIdentity first = members.get(0);
            if (members.size() > 1
                    || edges.getOrDefault(first, ImmutableSet.of()).contains(first)) {
                components.add(
                        new ExecutorDependencyReport.Component(labels(members), labels(cycleThrough(members, edges))));
            }
        }
        return components.build();
    }

    /** Groups endpoints by mutual reachability. Each root identifies exactly one component. */
    private static Map<ExecutorIdentity, ExecutorIdentity> componentRoots(
            ImmutableMap<ExecutorIdentity, ImmutableSet<ExecutorIdentity>> edges) {
        // Kosaraju's algorithm visits each edge in both directions. In reverse finish order,
        // the transpose can only reach this component or one already assigned. Both walks
        // are iterative and retain linear space even for a long chain of acyclic dependencies.
        Traverser<ExecutorIdentity> forward = Traverser.forGraph(node -> edges.getOrDefault(node, ImmutableSet.of()));
        ImmutableList<ExecutorIdentity> finished = ImmutableList.copyOf(forward.depthFirstPostOrder(edges.keySet()));
        ArrayListMultimap<ExecutorIdentity, ExecutorIdentity> incoming = ArrayListMultimap.create();
        edges.forEach((from, targets) -> {
            for (ExecutorIdentity to : targets) {
                incoming.put(to, from);
            }
        });
        Map<ExecutorIdentity, ExecutorIdentity> roots = new HashMap<>();
        ArrayDeque<ExecutorIdentity> frontier = new ArrayDeque<>();
        for (ExecutorIdentity root : finished.reverse()) {
            if (roots.putIfAbsent(root, root) != null) {
                continue;
            }
            frontier.add(root);
            while (!frontier.isEmpty()) {
                for (ExecutorIdentity previous : incoming.get(frontier.remove())) {
                    if (roots.putIfAbsent(previous, root) == null) {
                        frontier.add(previous);
                    }
                }
            }
        }
        return roots;
    }
}
