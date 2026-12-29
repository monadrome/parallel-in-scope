package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkArgument;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;

/**
 * An immutable snapshot of dependencies declared by nested calls in one {@link ParRuntime}.
 * Each endpoint is the set of ids registered for one supplied executor object. Keeping this
 * report retains those labels and no executor references.
 *
 * <p>Dependencies accumulate across calls. They describe the executors selected at admission,
 * even when a task later runs inline, submission fails, a combine never runs, or an adopted
 * future is already complete. A cycle can span unrelated requests. It establishes neither
 * simultaneous waiting nor starvation. Work outside these calls and undeclared producers
 * can also create dependencies the runtime cannot see.
 */
public final class ExecutorDependencyReport {
    private final ImmutableList<Dependency> dependencies;
    private final ImmutableList<Component> cyclicComponents;

    ExecutorDependencyReport(ImmutableList<Dependency> dependencies, ImmutableList<Component> cyclicComponents) {
        this.dependencies = dependencies;
        this.cyclicComponents = cyclicComponents;
    }

    /** One directed dependency. A self-dependency has equal endpoint sets. */
    public static final class Dependency {
        private final ImmutableSet<ParId> from;
        private final ImmutableSet<ParId> to;

        Dependency(ImmutableSet<ParId> from, ImmutableSet<ParId> to) {
            this.from = from;
            this.to = to;
        }

        /**
         * Returns every registered id of the calling task's executor.
         *
         * @return all registration aliases of the executor at the start of this edge
         */
        public ImmutableSet<ParId> from() {
            return from;
        }

        /**
         * Returns every registered id of the selected executor or declared producer.
         *
         * @return all registration aliases of the executor at the end of this edge
         */
        public ImmutableSet<ParId> to() {
            return to;
        }
    }

    /**
     * Returns each distinct directed executor pair once, including acyclic edges and self-loops.
     * The list has no chronological ordering guarantee.
     *
     * @return the distinct directed edges observed by this runtime
     */
    public ImmutableList<Dependency> dependencies() {
        return dependencies;
    }

    /**
     * Returns the cyclic strongly connected components of {@link #dependencies()}, ordered by
     * the first registration of each component's members. An empty list permits acyclic edges.
     *
     * @return the components containing a directed cycle, including self-loops
     */
    public ImmutableList<Component> cyclicComponents() {
        return cyclicComponents;
    }

    /**
     * Returns counts only, keeping application labels out of logs.
     */
    @Override
    public String toString() {
        return "ExecutorDependencyReport[dependencies=" + dependencies.size() + ", cyclicComponents="
                + cyclicComponents.size() + ']';
    }

    /**
     * One cyclic strongly connected component of the dependency graph, with one concrete
     * cycle through it. Each executor is given as the set of every {@link ParId} it is registered
     * under: several ids may share one executor, which is still one node.
     */
    public static final class Component {
        private final ImmutableList<ImmutableSet<ParId>> members;
        private final ImmutableList<ImmutableSet<ParId>> cycle;

        Component(ImmutableList<ImmutableSet<ParId>> members, ImmutableList<ImmutableSet<ParId>> cycle) {
            checkArgument(!cycle.isEmpty(), "a cyclic component needs a cycle");
            this.members = members;
            this.cycle = cycle;
        }

        /**
         * Returns every executor of the component, in registration order.
         *
         * @return each member executor as its registered ids
         */
        public ImmutableList<ImmutableSet<ParId>> members() {
            return members;
        }

        /**
         * Returns one representative cycle in dependency order. The last executor points to
         * the first. A single entry represents a self-loop. Other edges in this component
         * remain visible through {@link ExecutorDependencyReport#dependencies()}.
         *
         * @return the executors of the cycle as their registered ids
         */
        public ImmutableList<ImmutableSet<ParId>> cycle() {
            return cycle;
        }

        @Override
        public String toString() {
            return "Component[members=" + members.size() + ", cycle=" + cycle.size() + ']';
        }
    }
}
