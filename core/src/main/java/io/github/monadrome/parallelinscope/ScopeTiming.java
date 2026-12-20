package io.github.monadrome.parallelinscope;

/** One synchronous caller's measurement. No reference to it escapes to executors or results. */
final class ScopeTiming {
    private final long started = System.nanoTime();
    private long cleanupNanos;

    /** Samples the existing bounded wait before the caller builds the frozen result. */
    void cleanupFinished(long cleanupStart) {
        cleanupNanos = System.nanoTime() - cleanupStart;
    }

    /** Includes admission and result freezing, excluding counter updates. */
    long elapsedNanos() {
        return System.nanoTime() - started;
    }

    /** Time spent at the execution and observation barriers. */
    long cleanupNanos() {
        return cleanupNanos;
    }
}
