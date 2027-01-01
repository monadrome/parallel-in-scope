package io.github.monadrome.parallelinscope;

import java.util.concurrent.ThreadFactory;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/** Saves caller interruption across synchronous thread creation, context copying, startup waits and shutdown. */
final class ParRuntimeInterrupt {
    private boolean interrupted;

    /**
     * Run on the caller. On exit, restore its entry flag, any recorded interrupt or an
     * escaping InterruptedException. A refused restore leaves the action's outcome intact.
     * The record belongs to this invocation and must stay on the calling thread.
     */
    static <T extends @Nullable Object> T preserve(Function<ParRuntimeInterrupt, T> action) {
        ParRuntimeInterrupt caller = new ParRuntimeInterrupt();
        caller.observe();
        try {
            return action.apply(caller);
        } catch (Throwable failure) {
            // A thread factory in another JVM language can throw a checked exception.
            caller.recordFailure(failure);
            throw failure;
        } finally {
            caller.restore();
        }
    }

    /** Queue installation and removal are uninterruptible. Restore only outside the JDK queue lock. */
    static <T extends @Nullable Object> T withDeferredInterrupt(Function<ParRuntimeInterrupt, T> operation) {
        ParRuntimeInterrupt caller = new ParRuntimeInterrupt();
        caller.deferPending();
        try {
            return operation.apply(caller);
        } catch (Throwable failure) {
            caller.recordFailure(failure);
            throw failure;
        } finally {
            caller.restore();
        }
    }

    /** Observe both handoffs between TTL clearing, ordinary inheritance and TTL restoration. */
    ThreadFactory observingCopies(ThreadFactory factory) {
        return command -> {
            observe();
            try {
                return factory.newThread(command);
            } finally {
                observe();
            }
        };
    }

    /** Restore outside pool and quiescence locks, even when the shutdown owner is a listener. */
    void restore() {
        // Earlier restoration can interrupt the next retry before the probe returns.
        if (interrupted) {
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

    /** A synchronous callback can receive a signal that the next callback consumes. */
    void observe() {
        try {
            interrupted |= Thread.currentThread().isInterrupted();
        } catch (Throwable refused) {
            // A failing status query must not replace an exception from the factory.
        }
    }

    /** A contended JDK pool lock can call interrupt() before its unlock guard is in place. */
    void deferPending() {
        // Always consume the pending flag, even when we already owe the caller a restore.
        interrupted |= Thread.interrupted();
    }

    /** Even an unchecked Java callback can propagate a checked interruption from another JVM language. */
    void recordFailure(Throwable failure) {
        interrupted |= failure instanceof InterruptedException;
    }

    /** Defer restoring an interrupt consumed by a wait until all retries have finished. */
    void record() {
        interrupted = true;
    }
}
