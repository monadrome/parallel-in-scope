package io.github.monadrome.parallelinscope;

import java.lang.ref.WeakReference;
import org.jspecify.annotations.Nullable;

/** An inline cancellation can fail several levels below the target the caller is retiring. */
abstract class CancellationTarget {
    /** Only the recovering caller reads and writes failed, even if another thread wins cancellation. */
    static final class Recovery extends WeakReference<Thread> {
        boolean failed;

        Recovery() {
            super(Thread.currentThread());
        }
    }

    // Installed only for the duration of the caller's recovery action. A task never
    // receives the admission, the metrics or a strong reference to the caller.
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

    /** Only an error walks the chain. Listeners may log it before the outer cancel returns. */
    final void rememberCancellationFailure() {
        for (CancellationTarget target = this; target != null; target = target.cancellationParent()) {
            Recovery caller = target.recovery;
            if (caller != null && caller.get() == Thread.currentThread()) {
                caller.failed = true;
                return;
            }
        }
    }
}
