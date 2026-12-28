package io.github.monadrome.parallelinscope;

import io.github.monadrome.parallelinscope.ScopeLifecycleMetrics.Attempt;
import org.jspecify.annotations.Nullable;

/**
 * One synchronous invocation, confined to its caller. Construction consumes no runtime
 * services. Only startup runs under admission, even for an executor that runs tasks inline.
 *
 * @param <D> strategy-specific input to freezing
 * @param <R> immutable result delivered to the caller
 */
abstract class AbstractScope<D, R> {
    @FunctionalInterface
    interface Recorder<R> {
        void record(ParRuntimeStats.Counts counts, R result, @Nullable ScopeTiming timing);
    }

    private final ParRuntime runtime;
    private final String name;
    private final ParRuntimeStats.Kind kind;

    AbstractScope(ParRuntime runtime, String name, ParRuntimeStats.Kind kind) {
        this.runtime = runtime;
        this.name = name;
        this.kind = kind;
    }

    /** Prepare, bind and submit. A partial start must retire its prefix before leaving admission. */
    abstract ScopeExit<D, R> start(ParRuntime.Admission admission);

    /** Recover inputs acquired before admission, including when the runtime refuses entry. */
    void abort(Throwable failure, ParRuntime.Admission admission) {
        // Ordinary batches have no resources until start.
    }

    /** After one admission, the caller waits for the decision, execution exit and observations, then freezes the result. */
    final R run(Recorder<R> recorder) {
        return run(runtime.startTiming(), recorder);
    }

    /** A group also measures consuming its declaration, before ownership passes to this scope. */
    final R run(@Nullable ScopeTiming timing, Recorder<R> recorder) {
        Attempt attempt = begin(timing);
        ParRuntime.Admission admission = new ParRuntime.Admission(attempt);
        boolean delivered = false;
        try {
            ScopeExit<D, R> exit = launch(admission);
            R result = exit.finish(runtime, timing, admission);
            delivered = true;
            recordResult(recorder, result, timing);
            return result;
        } finally {
            finishAttempt(attempt, delivered);
        }
    }

    private void recordResult(Recorder<R> recorder, R result, @Nullable ScopeTiming timing) {
        if (runtime.statistics != null) {
            try {
                recorder.record(runtime.statistics.scope(name, kind), result, timing);
            } catch (Throwable ignored) {
                // A broken observer cannot turn a frozen result into a failed call.
            }
        }
    }

    private static void finishAttempt(@Nullable Attempt attempt, boolean delivered) {
        if (attempt != null) {
            try {
                attempt.finish(delivered);
            } catch (Throwable ignored) {
                // Keep the original return value or exception, including suppressed failures.
            }
        }
    }

    private @Nullable Attempt begin(@Nullable ScopeTiming timing) {
        if (runtime.lifecycle == null || timing == null) {
            return null;
        }
        try {
            return new Attempt(runtime.lifecycle.scope(kind), timing);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private ScopeExit<D, R> launch(ParRuntime.Admission admission) {
        try {
            return runtime.whileOpen(admission, this::start, (exit, owner) -> exit.abort(owner, admission));
        } catch (Throwable failure) {
            ParRuntime.cleanupAfterFailure(failure, () -> abort(failure, admission));
            throw failure;
        }
    }
}
