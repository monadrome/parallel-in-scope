package io.github.monadrome.parallelinscope;

import java.lang.ref.WeakReference;
import org.jspecify.annotations.Nullable;

/** Caller attribution for independent cancellation of a token's hooks and a task's future. */
abstract class CancellationTarget {
    // A token may cancel inline through a Guava listener that logs a runtime exception
    // instead of propagating it to the caller. Never retain the thread or the exception.
    private volatile @Nullable WeakReference<Thread> failedCancellationCaller;

    /** Exclude cancellation failures that preceded startup recovery. */
    final void beginRecovery() {
        failedCancellationCaller = null;
    }

    final void rememberCancellationFailure() {
        try {
            failedCancellationCaller = new WeakReference<>(Thread.currentThread());
        } catch (Throwable ignored) {
            // Failure to capture attribution cannot interrupt cancellation.
        }
    }

    final boolean cancellationFailedOnCaller() {
        WeakReference<Thread> caller = failedCancellationCaller;
        return caller != null && caller.get() == Thread.currentThread();
    }
}
