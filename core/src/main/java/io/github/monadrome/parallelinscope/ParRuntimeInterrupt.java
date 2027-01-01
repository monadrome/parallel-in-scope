package io.github.monadrome.parallelinscope;

import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/** Saves caller interruption across synchronous thread creation, context copying and startup waits. */
final class ParRuntimeInterrupt {
    private boolean interrupted = Thread.currentThread().isInterrupted();

    private ParRuntimeInterrupt() {}

    /**
     * Run on the caller. On exit, restore its entry flag, any recorded interrupt or an
     * escaping InterruptedException. A refused restore leaves the action's outcome intact.
     * The record belongs to this invocation and must stay on the calling thread.
     */
    static <T extends @Nullable Object> T preserve(Function<ParRuntimeInterrupt, T> action) {
        ParRuntimeInterrupt caller = new ParRuntimeInterrupt();
        try {
            return action.apply(caller);
        } catch (Throwable failure) {
            // A thread factory in another JVM language can throw a checked exception.
            caller.interrupted |= failure instanceof InterruptedException;
            throw failure;
        } finally {
            // Earlier restoration can interrupt the next retry before the probe returns.
            if (caller.interrupted) {
                try {
                    Thread thread = Thread.currentThread();
                    if (!thread.isInterrupted()) {
                        thread.interrupt();
                    }
                } catch (Throwable refused) {
                    // A custom thread can refuse its own interrupt. Preserve the action's result.
                }
            }
        }
    }

    /** Defer restoring an interrupt consumed by a wait until all retries have finished. */
    void record() {
        interrupted = true;
    }
}
