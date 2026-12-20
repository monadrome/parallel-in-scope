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

    /** Stop at the outer result, before leaving admission can shut down runtime services. */
    static <R> R frozen(@Nullable ScopeTiming timing, R result) {
        if (timing != null) {
            timing.elapsedNanos = System.nanoTime() - timing.started;
        }
        return result;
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
