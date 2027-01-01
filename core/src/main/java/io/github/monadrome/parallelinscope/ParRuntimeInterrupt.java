package io.github.monadrome.parallelinscope;

/** Carries interruption through service shutdown or an injected diagnostic handoff. */
final class ParRuntimeInterrupt {
    private boolean interrupted;

    /** Preserve the signal across an injected executor that can consume it. */
    static void preserve(Runnable action) {
        ParRuntimeInterrupt caller = new ParRuntimeInterrupt();
        caller.interrupted = Thread.currentThread().isInterrupted();
        try {
            action.run();
        } catch (Throwable failure) {
            caller.recordFailure(failure);
            throw failure;
        } finally {
            caller.restore();
        }
    }

    /** Restore outside pool and quiescence locks, even when the shutdown owner is a listener. */
    void restore() {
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

    /** A contended JDK pool lock can call interrupt() before its unlock guard is in place. */
    void deferPending() {
        // Always consume the pending flag, even when we already owe the caller a restore.
        interrupted |= Thread.interrupted();
    }

    /** Even an unchecked Java callback can propagate a checked interruption from another JVM language. */
    void recordFailure(Throwable failure) {
        interrupted |= failure instanceof InterruptedException;
    }
}
