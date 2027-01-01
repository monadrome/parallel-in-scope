package io.github.monadrome.parallelinscope;

import java.lang.ref.WeakReference;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/** An inline cancellation can fail several levels below the target the caller is retiring. */
abstract class CancellationTarget {
    /** Only the recovering caller reads and writes failed, even if another thread wins cancellation. */
    static final class Recovery extends WeakReference<Thread> {
        boolean failed;

        static Recovery captureCaller() {
            return new Recovery();
        }

        Recovery() {
            super(Thread.currentThread());
        }
    }

    // The recovering caller owns this weak reference for the duration of the action.
    // A task can borrow it while delivering that caller's cancellation listeners.
    private volatile @Nullable Recovery recovery;

    /** The existing cancellation edge. Submission signals have no owning token. */
    @Nullable
    CancellationToken cancellationParent() {
        return null;
    }

    final void observeCancellation(Recovery caller, Runnable action) {
        recovery = caller;
        try {
            action.run();
        } finally {
            recovery = null;
        }
    }

    /**
     * A JVM callback can throw a checked exception through a method with no throws clause.
     * Preserve its identity when reporting it after cancellation cleanup.
     */
    @SuppressWarnings("unchecked")
    static <E extends Throwable> void rethrowCancellationFailure(Throwable failure) throws E {
        throw (E) failure;
    }

    /** Reports the operation and exception class at warn level and isolates logging failures. */
    static void warnFailure(Logger logger, String operation, Throwable failure) {
        logInline(() -> logger.warn("{} {}", operation, failure.getClass().getName()));
    }

    /** Protect the caller's interrupt and the remaining work across an inline diagnostic. */
    static void logInline(Runnable diagnostic) {
        // Keep an existing interrupt in custody across the inline provider call. Thread.interrupted()
        // reads the current thread directly, even when an application overrides isInterrupted().
        boolean interrupted = Thread.interrupted();
        try {
            diagnostic.run();
        } catch (Throwable loggingFailure) {
            interrupted |= loggingFailure instanceof InterruptedException;
        } finally {
            if (interrupted) {
                try {
                    Thread.currentThread().interrupt();
                } catch (Throwable refused) {
                    // A custom thread can refuse even its own interrupt. Continue the original delivery.
                }
            }
        }
    }

    /** The closest recovery action that the current caller owns on this cancellation path. */
    final @Nullable Recovery currentRecovery() {
        for (CancellationTarget target = this; target != null; target = target.cancellationParent()) {
            Recovery caller = target.recovery;
            if (caller != null && caller.get() == Thread.currentThread()) {
                return caller;
            }
        }
        return null;
    }

    final void rememberCancellationFailure() {
        Recovery caller = currentRecovery();
        if (caller != null) {
            caller.failed = true;
        }
    }
}
