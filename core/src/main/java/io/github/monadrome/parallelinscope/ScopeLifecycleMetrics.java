package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Verify.verifyNotNull;

import com.google.common.collect.ImmutableMap;
import io.github.monadrome.parallelinscope.ParRuntimeStats.Kind;
import io.github.monadrome.parallelinscope.ParRuntimeStats.Timer;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * Cumulative measurements of synchronous scope attempts in one runtime, grouped by kind.
 * Available through {@link ParRuntime#scopeLifecycleMetrics()} when enabled on the builder.
 * Reads are independent and can disagree during concurrent updates. Read after the callers
 * return for settled totals. Closing a runtime does not clear them.
 */
public final class ScopeLifecycleMetrics {
    /** Where the primary exception prevented delivery of a frozen result. */
    public enum Stage {
        /** Runtime admission was refused. */
        ADMISSION,
        /** Preparation, binding, submission or leaving admission failed. */
        STARTUP,
        /** Waiting for the scope decision failed. */
        DECISION,
        /** Normal cleanup threw before the result could be frozen. */
        CLEANUP,
        /** Constructing the frozen result failed. */
        FREEZE
    }

    /** The reason the caller waited for execution exit and observation publication. */
    public enum Path {
        /** Cleanup after obtaining a decision. */
        NORMAL,
        /** Recovery from an exception. */
        RECOVERY
    }

    /** Evidence at the two original checks, even when later signals arrive before freezing. */
    public enum WaitOutcome {
        /** Both checks succeeded. */
        CONFIRMED,
        /** Only execution exit was unconfirmed at its check. */
        EXIT_UNCONFIRMED,
        /** Only observation publication was unconfirmed at its check. */
        PUBLICATION_UNCONFIRMED,
        /** Neither check confirmed completion. */
        BOTH_UNCONFIRMED;

        static WaitOutcome of(boolean exited, boolean published) {
            if (exited) {
                return published ? CONFIRMED : PUBLICATION_UNCONFIRMED;
            }
            return published ? EXIT_UNCONFIRMED : BOTH_UNCONFIRMED;
        }
    }

    private final ImmutableMap<Kind, Counts> scopes;

    ScopeLifecycleMetrics(ParRuntimeStats results) {
        scopes = buckets(Kind.values(), kind -> new Counts(results, kind));
    }

    private static <K, V> ImmutableMap<K, V> buckets(K[] keys, Function<K, V> factory) {
        ImmutableMap.Builder<K, V> result = ImmutableMap.builder();
        for (K key : keys) {
            result.put(key, factory.apply(key));
        }
        return result.build();
    }

    /**
     * Returns the live measurements across all operations of the supplied kind.
     *
     * @param kind the scope kind to inspect
     * @return live counts and timers aggregated across operation names
     */
    public Counts scope(Kind kind) {
        return verifyNotNull(scopes.get(checkNotNull(kind, "kind cannot be null")));
    }

    /** Live lifecycle measurements for one scope kind. */
    public static final class Counts {
        private final ParRuntimeStats results;
        private final Kind kind;
        private final LongAdder started = new LongAdder();
        private final LongAdder attempts = new LongAdder();
        private final LongAdder failures = new LongAdder();
        private final ImmutableMap<Stage, Timer> undelivered = buckets(Stage.values(), ignored -> new Timer());
        private final ImmutableMap<Path, ImmutableMap<WaitOutcome, LongAdder>> waits =
                buckets(Path.values(), path -> buckets(WaitOutcome.values(), ignored -> new LongAdder()));

        private Counts(ParRuntimeStats results, Kind kind) {
            this.results = results;
            this.kind = kind;
        }

        /**
         * Counts attempts before admission, including refusals. Subtract {@link #delivered()} and
         * each stage's {@link #undelivered(Stage)} to estimate the number still in progress.
         * Concurrent reads can briefly give a negative estimate.
         *
         * @return the cumulative number of attempts, including ones still in progress
         */
        public long started() {
            return started.sum();
        }

        /**
         * Frozen results, including failed and cancelled results, summed over all operation buckets.
         *
         * @return the number of results returned, regardless of the scope outcome
         */
        public long delivered() {
            return results.completedScopes(kind);
        }

        /**
         * Attempts that ended by throwing at the given stage without delivering a result.
         *
         * @param stage the stage of the primary exception
         * @return the count of attempts that threw at this stage
         */
        public long undelivered(Stage stage) {
            return undeliveredDuration(stage).count();
        }

        /**
         * Whole caller time including recovery, grouped by the stage of the primary exception.
         *
         * @param stage the stage of the primary exception
         * @return a timer covering the full attempt through exceptional recovery
         */
        public Timer undeliveredDuration(Stage stage) {
            return verifyNotNull(undelivered.get(checkNotNull(stage, "stage cannot be null")));
        }

        /**
         * Scopes that attempted exceptional recovery, including cancellation without waiting.
         *
         * @return the number of scopes that entered recovery, including those that skipped waiting
         */
        public long cleanupAttempts() {
            return attempts.sum();
        }

        /**
         * Scopes where exceptional recovery threw. A wait timeout alone does not count.
         *
         * @return the count of scopes where recovery itself threw
         */
        public long cleanupFailures() {
            return failures.sum();
        }

        /**
         * Waits with two check results. Incomplete or skipped checks contribute no sample.
         *
         * @param path normal cleanup or exceptional recovery
         * @param outcome the pair of exit and publication check results
         * @return the count of waits matching both the path and the observed outcome
         */
        public long cleanupWaits(Path path, WaitOutcome outcome) {
            return bucket(path, outcome).sum();
        }

        private LongAdder bucket(Path path, WaitOutcome outcome) {
            return verifyNotNull(verifyNotNull(waits.get(checkNotNull(path, "path cannot be null")))
                    .get(checkNotNull(outcome, "outcome cannot be null")));
        }
    }

    /** Caller-local facts. Never installed in a task, result, thread local or registry. */
    static final class Attempt {
        private final Counts counts;
        private final ScopeTiming timing;
        Stage stage = Stage.ADMISSION;
        boolean recovering;
        boolean recoveryFailed;

        @Nullable
        WaitOutcome normal;

        @Nullable
        WaitOutcome recovery;

        Attempt(Counts counts, ScopeTiming timing) {
            this.counts = counts;
            this.timing = timing;
            counts.started.increment();
        }

        void finish(boolean delivered) {
            if (!delivered) {
                counts.undeliveredDuration(stage).record(timing.elapsedSoFar());
                // A plain batch can retire its token and still deliver an empty result.
                if (recovering) {
                    counts.attempts.increment();
                }
                if (recoveryFailed) {
                    counts.failures.increment();
                }
            }
            if (normal != null) {
                counts.bucket(Path.NORMAL, normal).increment();
            }
            if (recovery != null) {
                counts.bucket(Path.RECOVERY, recovery).increment();
            }
        }
    }
}
