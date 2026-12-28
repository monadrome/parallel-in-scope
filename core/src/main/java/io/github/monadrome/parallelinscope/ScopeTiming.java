package io.github.monadrome.parallelinscope;

import org.jspecify.annotations.Nullable;

/** One synchronous caller's measurement. No reference to it escapes to executors or results. */
final class ScopeTiming {
    private final long started = System.nanoTime();
    private long cleanupNanos;
    private long elapsedNanos;

    /** Samples the existing bounded wait before the caller builds the frozen result. */
    void cleanupFinished(long cleanupStart) {
        cleanupNanos = System.nanoTime() - cleanupStart;
    }

    /** Stop at the outer result before recording statistics. */
    static <R> R frozen(@Nullable ScopeTiming timing, R result) {
        if (timing != null) {
            timing.elapsedNanos = timing.elapsedSoFar();
        }
        return result;
    }

    /** Also used at exceptional exit, after recovery and before publishing the sample. */
    long elapsedSoFar() {
        return System.nanoTime() - started;
    }

    /** Includes admission and result freezing, excluding later bookkeeping. */
    long elapsedNanos() {
        return elapsedNanos;
    }

    /** Time spent at the execution and observation barriers. */
    long cleanupNanos() {
        return cleanupNanos;
    }
}
