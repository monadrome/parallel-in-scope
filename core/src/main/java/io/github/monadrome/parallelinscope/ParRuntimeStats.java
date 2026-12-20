package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Verify.verifyNotNull;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.ToLongFunction;
import org.jspecify.annotations.Nullable;

/**
 * Live, cumulative counters for public results returned by one runtime. Each call contributes
 * once, including a nested call. Reading or throwing from a result never contributes again.
 * Calls throwing before producing a result do not contribute.
 *
 * <p>Concurrent reads sample counters independently. Totals can be transiently inconsistent.
 * There is no reset, and reads remain available after shutdown. No tasks, results, failures
 * or unconfigured operation names are retained.
 */
public final class ParRuntimeStats {
    /** The public operation that returned a result. */
    public enum Kind {
        /** A map without a terminal combine. */
        BATCH,
        /** A map and its terminal combine, counted as one scope. */
        COMBINED_BATCH,
        /** A task group with or without a terminal combine. */
        GROUP,
        /** A race and all its candidates. */
        RACE
    }

    static final String OTHER = "other";
    private final ImmutableMap<String, ImmutableMap<Kind, Counts>> operations;

    private final ImmutableMap<Kind, Counts> other;

    /** Creates independent counters from validated names, including the required fallback. */
    ParRuntimeStats(ImmutableSet<String> names) {
        ImmutableMap.Builder<String, ImmutableMap<Kind, Counts>> map = ImmutableMap.builder();
        for (String name : names) {
            ImmutableMap.Builder<Kind, Counts> kinds = ImmutableMap.builder();
            for (Kind kind : Kind.values()) {
                kinds.put(kind, new Counts());
            }
            map.put(name, kinds.build());
        }
        operations = map.build();
        other = verifyNotNull(operations.get(OTHER));
    }

    /** Returns the fixed set of configured operation names including the fallback {@code other}. */
    public ImmutableSet<String> operations() {
        return operations.keySet();
    }

    /** Returns the live counts for this name and kind. Unconfigured names share {@code other}. */
    public Counts scope(String name, Kind kind) {
        checkNotNull(name, "name cannot be null");
        checkNotNull(kind, "kind cannot be null");
        ImmutableMap<Kind, Counts> byKind = operations.get(name);
        return verifyNotNull((byKind == null ? other : byKind).get(kind));
    }

    private long sum(ToLongFunction<Counts> read) {
        long total = 0;
        for (ImmutableMap<Kind, Counts> kinds : operations.values()) {
            for (Counts counts : kinds.values()) {
                total += read.applyAsLong(counts);
            }
        }
        return total;
    }

    /** Returns the number of scope results across all operations, including failures and cancellations. */
    public long completedScopes() {
        return sum(c -> c.confirmed.total() + c.unconfirmed.total());
    }

    /** Returns the number of failed scope results, excluding cancellations. */
    public long failedScopes() {
        return sum(c -> c.confirmed.failed() + c.unconfirmed.failed());
    }

    /** Returns the number of cancelled logical tasks, including cancelled combines. */
    public long cancelledTasks() {
        return sum(c -> c.tasks.cancelled() + c.combine.cancelled());
    }

    /** Returns the cumulative number of direct executions unconfirmed at result freeze. */
    public long unconfirmedExits() {
        return sum(Counts::unconfirmedExits);
    }

    /** Live counters for one operation and scope kind. */
    public static final class Counts {
        private final Outcomes confirmed = new Outcomes();
        private final Outcomes unconfirmed = new Outcomes();
        private final Outcomes tasks = new Outcomes();
        private final Outcomes combine = new Outcomes();
        private final LongAdder unconfirmedExits = new LongAdder();

        private Counts() {}

        /** Scope decisions with all direct execution exits confirmed. */
        public Outcomes confirmed() {
            return confirmed;
        }

        /** Scope decisions with at least one direct execution exit unconfirmed. */
        public Outcomes unconfirmed() {
            return unconfirmed;
        }

        /** Element, candidate or member outcomes, including positions never submitted. */
        public Outcomes tasks() {
            return tasks;
        }

        /** Declared combine outcomes, including skipped combines. */
        public Outcomes combine() {
            return combine;
        }

        /** Number of direct execution slots unconfirmed at return, summed across these calls. */
        public long unconfirmedExits() {
            return unconfirmedExits.sum();
        }

        private void recordScopeDecision(ScopeTermination result, Map<String, Integer> outstanding) {
            Outcomes outcomes = outstanding.isEmpty() ? confirmed : unconfirmed;
            outcomes.record(result.failureCause(), result.cancellationReason());
            for (int count : outstanding.values()) {
                unconfirmedExits.add(count);
            }
        }

        void record(TaskBatchResult<?> result) {
            recordScopeDecision(result.termination(), result.unexitedExecutions());
            elements(result);
        }

        void record(BatchCombinedResult<?, ?> result) {
            recordScopeDecision(result.termination(), result.unexitedExecutions());
            elements(result.batchResult());
            combine.record(result.terminalResult());
        }

        private void elements(TaskBatchResult<?> batch) {
            tasks.record(batch.results(), batch.termination().successful());
        }

        void record(BatchRaceResult<?> result) {
            recordScopeDecision(result.termination(), result.unexitedExecutions());
            // Winning does not imply that the other candidates succeeded.
            tasks.record(result.results(), false);
        }

        void record(TaskGroupResult<?> result) {
            recordScopeDecision(result.termination(), result.unexitedExecutions());
            tasks.record(result.results().values(), result.termination().successful());
            ImmediateResult<?> terminal = result.terminalResult();
            if (terminal != null) {
                combine.record(terminal);
            }
        }
    }

    /** Logical outcomes classified by the same attribution as the frozen result. */
    public static final class Outcomes {
        private final LongAdder successes = new LongAdder();
        private final ImmutableMap<FailureCause.Kind, LongAdder> failures = counters(FailureCause.Kind.values());
        private final ImmutableMap<CancellationReason.Kind, LongAdder> cancellations =
                counters(CancellationReason.Kind.values());

        private Outcomes() {}

        private static <K> ImmutableMap<K, LongAdder> counters(K[] kinds) {
            ImmutableMap.Builder<K, LongAdder> counters = ImmutableMap.builder();
            for (K kind : kinds) {
                counters.put(kind, new LongAdder());
            }
            return counters.build();
        }

        /** Number of successful outcomes. */
        public long successful() {
            return successes.sum();
        }

        /** Number of failures of the given kind. */
        public long failed(FailureCause.Kind kind) {
            return verifyNotNull(failures.get(checkNotNull(kind, "kind cannot be null")))
                    .sum();
        }

        /** Number of cancellations for the given reason. */
        public long cancelled(CancellationReason.Kind kind) {
            return verifyNotNull(cancellations.get(checkNotNull(kind, "kind cannot be null")))
                    .sum();
        }

        private long failed() {
            return failures.values().stream().mapToLong(LongAdder::sum).sum();
        }

        private long cancelled() {
            return cancellations.values().stream().mapToLong(LongAdder::sum).sum();
        }

        private long total() {
            return successful() + failed() + cancelled();
        }

        private void record(Collection<? extends ImmediateResult<?>> results, boolean allSuccessful) {
            if (allSuccessful) {
                successes.add(results.size());
            } else {
                for (ImmediateResult<?> result : results) {
                    record(result);
                }
            }
        }

        private void record(ImmediateResult<?> result) {
            record(result.failureCause(), result.cancellationReason());
        }

        private void record(@Nullable FailureCause failure, @Nullable CancellationReason cancellation) {
            if (failure != null) {
                verifyNotNull(failures.get(failure.kind())).increment();
            } else if (cancellation != null) {
                verifyNotNull(cancellations.get(cancellation.kind())).increment();
            } else {
                successes.increment();
            }
        }
    }
}
