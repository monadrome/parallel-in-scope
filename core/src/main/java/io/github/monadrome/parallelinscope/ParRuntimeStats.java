package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;
import static com.google.common.base.Verify.verifyNotNull;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.atomic.DoubleAdder;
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

    /** Disjoint ranges of logical tasks per scope, including any declared combine. */
    public enum SizeBucket {
        /** No tasks. */
        EMPTY("0", 0),
        /** One task. */
        ONE("1", 1),
        /** Two through four tasks. */
        TWO_TO_FOUR("2-4", 4),
        /** Five through sixteen tasks. */
        FIVE_TO_SIXTEEN("5-16", 16),
        /** Seventeen through sixty-four tasks. */
        SEVENTEEN_TO_SIXTY_FOUR("17-64", 64),
        /** At least sixty-five tasks. */
        OVER_SIXTY_FOUR("65+", Long.MAX_VALUE);

        private static final SizeBucket[] BUCKETS = values();
        private final String range;
        private final long upper;

        SizeBucket(String range, long upper) {
            this.range = range;
            this.upper = upper;
        }

        /** Returns the inclusive range used for the metric label. */
        public String range() {
            return range;
        }

        private static SizeBucket of(long size) {
            for (SizeBucket bucket : BUCKETS) {
                if (size <= bucket.upper) {
                    return bucket;
                }
            }
            throw new AssertionError(size);
        }
    }

    static final String OTHER = "other";
    private final ImmutableMap<String, ImmutableMap<Kind, Counts>> operations;

    private final ImmutableMap<Kind, Counts> other;
    private final boolean timingsEnabled;

    /** Creates independent counters from validated names, including the required fallback. */
    ParRuntimeStats(ImmutableSet<String> names, boolean timingsEnabled) {
        this.timingsEnabled = timingsEnabled;
        ImmutableMap.Builder<String, ImmutableMap<Kind, Counts>> map = ImmutableMap.builder();
        for (String name : names) {
            ImmutableMap.Builder<Kind, Counts> kinds = ImmutableMap.builder();
            for (Kind kind : Kind.values()) {
                kinds.put(kind, new Counts(timingsEnabled));
            }
            map.put(name, kinds.build());
        }
        operations = map.build();
        other = verifyNotNull(operations.get(OTHER));
    }

    /** Whether this runtime collects duration samples. */
    public boolean timingsEnabled() {
        return timingsEnabled;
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

    long completedScopes(Kind kind) {
        long total = 0;
        for (ImmutableMap<Kind, Counts> kinds : operations.values()) {
            Counts counts = verifyNotNull(kinds.get(kind));
            total += counts.confirmed.total() + counts.unconfirmed.total();
        }
        return total;
    }

    /** Returns the number of successful scopes, including winning races. */
    public long successfulScopes() {
        return sum(c -> c.confirmed.successful() + c.unconfirmed.successful());
    }

    /** Returns the number of cancelled scopes. */
    public long cancelledScopes() {
        return sum(c -> c.confirmed.cancelled() + c.unconfirmed.cancelled());
    }

    /** Returns the number of scopes with at least one unconfirmed direct execution exit. */
    public long unconfirmedScopes() {
        return sum(c -> c.unconfirmed.total());
    }

    /** Returns the number of failed scope results, excluding cancellations. */
    public long failedScopes() {
        return sum(c -> c.confirmed.failed() + c.unconfirmed.failed());
    }

    /** Returns the number of logical tasks, including skipped tasks and declared combines. */
    public long totalTasks() {
        return sum(c -> c.tasks.total() + c.combine.total());
    }

    /** Returns the number of successful logical tasks, including successful combines. */
    public long successfulTasks() {
        return sum(c -> c.tasks.successful() + c.combine.successful());
    }

    /** Returns the number of failed logical tasks, including failed combines. */
    public long failedTasks() {
        return sum(c -> c.tasks.failed() + c.combine.failed());
    }

    /** Returns the number of cancelled logical tasks, including cancelled combines. */
    public long cancelledTasks() {
        return sum(c -> c.tasks.cancelled() + c.combine.cancelled());
    }

    /** Returns the cumulative number of direct executions unconfirmed at result freeze. */
    public long unconfirmedExits() {
        return sum(Counts::unconfirmedExits);
    }

    private static <K> ImmutableMap<K, LongAdder> counters(K[] kinds) {
        ImmutableMap.Builder<K, LongAdder> counters = ImmutableMap.builder();
        for (K kind : kinds) {
            counters.put(kind, new LongAdder());
        }
        return counters.build();
    }

    /** Live counters for one operation and scope kind. */
    public static final class Counts {
        private final Outcomes confirmed = new Outcomes();
        private final Outcomes unconfirmed = new Outcomes();
        private final Outcomes tasks = new Outcomes();
        private final Outcomes combine = new Outcomes();
        private final LongAdder unconfirmedExits = new LongAdder();

        private final ImmutableMap<SizeBucket, LongAdder> sizes = counters(SizeBucket.values());
        private final @Nullable Timings timings;

        private Counts(boolean timed) {
            timings = timed ? new Timings() : null;
        }

        /**
         * Number of returned scopes in the given size range. Each scope contributes to one range.
         *
         * @throws NullPointerException if the bucket is null
         */
        public long size(SizeBucket bucket) {
            return verifyNotNull(sizes.get(checkNotNull(bucket, "bucket cannot be null")))
                    .sum();
        }

        /**
         * Returns live duration measurements for this operation and kind.
         *
         * @throws IllegalStateException if neither timing nor lifecycle metrics were enabled
         */
        public Timings timings() {
            checkState(timings != null, "timings disabled");
            return timings;
        }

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

        private void recordScopeDecision(
                ScopeTermination result, Map<String, Integer> outstanding, long size, @Nullable ScopeTiming timing) {
            if (timing != null) {
                Timings samples = verifyNotNull(timings);
                samples.scopeDuration.record(timing.elapsedNanos());
                samples.cleanupDuration.record(timing.cleanupNanos());
            }
            verifyNotNull(sizes.get(SizeBucket.of(size))).increment();
            Outcomes outcomes = outstanding.isEmpty() ? confirmed : unconfirmed;
            outcomes.record(result.failureCause(), result.cancellationReason());
            for (int count : outstanding.values()) {
                unconfirmedExits.add(count);
            }
        }

        void record(TaskBatchResult<?> result, @Nullable ScopeTiming timing) {
            recordScopeDecision(
                    result.termination(),
                    result.unexitedExecutions(),
                    result.results().size(),
                    timing);
            positions(
                    result.results(), result.completions(), result.termination().successful());
        }

        void record(BatchCombinedResult<?, ?> result, @Nullable ScopeTiming timing) {
            TaskBatchResult<?> batch = result.batchResult();
            recordScopeDecision(
                    result.termination(),
                    result.unexitedExecutions(),
                    batch.results().size() + 1L,
                    timing);
            positions(batch.results(), batch.completions(), batch.termination().successful());
            recordCombine(result.terminalResult(), result.terminal());
        }

        private void recordCombine(ImmediateResult<?> result, @Nullable TaskExitObservation<?> observation) {
            combine.record(result);
            if (timings != null) {
                timings.combine.record(observation);
            }
        }

        private void positions(
                Collection<? extends ImmediateResult<?>> results,
                Collection<? extends @Nullable TaskExitObservation<?>> observations,
                boolean allSuccessful) {
            tasks.record(results, allSuccessful);
            if (timings != null) {
                timings.tasks.record(results.size(), observations);
            }
        }

        void record(BatchRaceResult<?> result, @Nullable ScopeTiming timing) {
            recordScopeDecision(
                    result.termination(),
                    result.unexitedExecutions(),
                    result.results().size(),
                    timing);
            // Winning does not imply that the other candidates succeeded.
            positions(result.results(), result.completions(), false);
        }

        void record(TaskGroupResult<?> result, @Nullable ScopeTiming timing) {
            ImmediateResult<?> terminal = result.terminalResult();
            int members = result.results().size();
            recordScopeDecision(
                    result.termination(), result.unexitedExecutions(), members + (terminal == null ? 0L : 1L), timing);
            positions(
                    result.results().values(),
                    result.members().values(),
                    result.termination().successful());
            if (terminal != null) {
                recordCombine(terminal, result.terminal());
            }
        }
    }

    /** Measurements collected by {@link ParRuntime.Builder#recordTimings()}. */
    public static final class Timings {
        private final Timer scopeDuration = new Timer();
        private final Timer cleanupDuration = new Timer();
        private final TaskTimings tasks = new TaskTimings();
        private final TaskTimings combine = new TaskTimings();

        private Timings() {}

        /** Elapsed caller time from scope entry through result freezing, including cleanup. */
        public Timer scopeDuration() {
            return scopeDuration;
        }

        /** Subset of caller time spent at the bounded execution exit and observation barriers. */
        public Timer cleanupDuration() {
            return cleanupDuration;
        }

        /** Timings of elements, candidates or group members. */
        public TaskTimings tasks() {
            return tasks;
        }

        /** Timings of declared terminal combines. */
        public TaskTimings combine() {
            return combine;
        }
    }

    /**
     * Paired wait and execution samples for started tasks observed at result freeze.
     * {@link #untimed()} counts the remaining positions, distinguishing known non-starts
     * from missing observations.
     */
    public static final class TaskTimings {
        private final Timer waitDuration = new Timer();
        private final Timer executionDuration = new Timer();
        private final Timer preSubmissionDuration = new Timer();
        private final Timer dispatchDuration = new Timer();
        private final LongAdder neverStarted = new LongAdder();
        private final LongAdder missingObservations = new LongAdder();

        private TaskTimings() {}

        /** Preparation to start, including window and input waits. See {@link TaskExitObservation#waitTime()}. */
        public Timer waitDuration() {
            return waitDuration;
        }

        /**
         * Preparation to the executor handoff, including any window or combine input wait.
         * Only started tasks with a frozen observation and a handoff contribute to both parts
         * of the wait. Adopted sources have no handoff and contribute only to the full wait
         * and execution timers.
         */
        public Timer preSubmissionDuration() {
            return preSubmissionDuration;
        }

        /**
         * From just before calling the executor to execution start, including inline dispatch.
         * This can include scheduling and context setup as well as queueing. Uses the same
         * samples as {@link #preSubmissionDuration()}.
         */
        public Timer dispatchDuration() {
            return dispatchDuration;
        }

        /** Start to exit. See {@link TaskExitObservation#executionTime()}. */
        public Timer executionDuration() {
            return executionDuration;
        }

        /** Available observations with the never-started marker, including skipped combines. */
        public long neverStarted() {
            return neverStarted.sum();
        }

        /** Positions without a final observation at freeze. Their execution state is unknown here. */
        public long missingObservations() {
            return missingObservations.sum();
        }

        /** Sum of {@link #neverStarted()} and {@link #missingObservations()}. */
        public long untimed() {
            return neverStarted() + missingObservations();
        }

        private void record(int declared, Collection<? extends @Nullable TaskExitObservation<?>> observations) {
            // Groups omit missing observations. Batches and races keep null positions.
            if (declared > observations.size()) {
                missingObservations.add(declared - observations.size());
            }
            for (TaskExitObservation<?> observation : observations) {
                record(observation);
            }
        }

        private void record(@Nullable TaskExitObservation<?> observation) {
            if (observation == null) {
                missingObservations.increment();
                return;
            }
            if (observation.neverStarted()) {
                neverStarted.increment();
                return;
            }
            waitDuration.record(observation.waitTime().toNanos());
            executionDuration.record(observation.executionTime().toNanos());
            Long handoff = observation.handoffTimeNanos();
            if (handoff != null) {
                preSubmissionDuration.record(handoff - observation.submitTimeNanos());
                dispatchDuration.record(observation.startTimeNanos() - handoff);
            }
        }
    }

    /** Cumulative distribution summary retaining only sample count and total duration. */
    public static final class Timer {
        private final LongAdder count = new LongAdder();
        private final DoubleAdder totalNanos = new DoubleAdder();

        Timer() {}

        /** Number of samples, including genuine zero durations. */
        public long count() {
            return count.sum();
        }

        /** Sum of durations in nanoseconds. Floating point avoids overflow of a long total. */
        public double totalNanos() {
            return totalNanos.sum();
        }

        void record(long nanos) {
            totalNanos.add((double) nanos);
            count.increment();
        }
    }

    /** Logical outcomes classified by the same attribution as the frozen result. */
    public static final class Outcomes {
        private final LongAdder successes = new LongAdder();
        private final ImmutableMap<FailureCause.Kind, LongAdder> failures = counters(FailureCause.Kind.values());
        private final ImmutableMap<CancellationReason.Kind, LongAdder> cancellations =
                counters(CancellationReason.Kind.values());

        private Outcomes() {}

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

        /** Number of failures across all causes. */
        public long failed() {
            return sumReasons(failures.values());
        }

        /** Number of cancellations across all reasons. */
        public long cancelled() {
            return sumReasons(cancellations.values());
        }

        private static long sumReasons(Iterable<LongAdder> counters) {
            long total = 0;
            for (LongAdder counter : counters) {
                total += counter.sum();
            }
            return total;
        }

        /** Number of outcomes of all kinds. */
        public long total() {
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
