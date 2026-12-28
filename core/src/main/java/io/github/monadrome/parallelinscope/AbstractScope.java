package io.github.monadrome.parallelinscope;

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
    void abort(Throwable failure) {
        // Ordinary batches have no resources until start.
    }

    /** After one admission, the caller waits for the decision, execution exit and observations, then freezes the result. */
    final R run(Recorder<R> recorder) {
        return run(runtime.startTiming(), recorder);
    }

    /** A group also measures consuming its declaration, before ownership passes to this scope. */
    final R run(@Nullable ScopeTiming timing, Recorder<R> recorder) {
        ScopeExit<D, R> exit;
        try {
            exit = runtime.whileOpen(this::start, ScopeExit::abort);
        } catch (Throwable failure) {
            ParRuntime.cleanupAfterFailure(failure, () -> abort(failure));
            throw failure;
        }

        R result = exit.finish(runtime, timing);
        if (runtime.statistics != null) {
            recorder.record(runtime.statistics.scope(name, kind), result, timing);
        }
        return result;
    }
}
