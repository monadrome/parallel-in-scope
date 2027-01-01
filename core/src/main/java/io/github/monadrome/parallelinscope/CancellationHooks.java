package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;

import com.google.common.annotations.VisibleForTesting;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The cancellation hooks of one task execution: {@link Checkpoints#onCancellation} aborts and the
 * wait windows of the {@link Checkpoints} blocking adapters.
 *
 * <p>An instance holds exactly one state listener on the execution's cancellation token, added
 * when the instance is created. After state publication the broadcasting thread fires the
 * hooks that are still armed. A successful {@code COMPLETED} commit fires nothing. The
 * registering thread also checks for cancellation after adding a hook. Whichever thread
 * claims the registration first fires it exactly once.
 *
 * <p>Only the execution's own thread creates an instance, adds hooks, and calls {@link #close()};
 * any thread may fire or remove a hook. {@link #close()} runs at execution exit, disarms every hook
 * still registered, and removes the listener. Batch elements share one token, so without this a
 * finished element's abort would fire on a later commit caused by a sibling.
 */
final class CancellationHooks implements Consumer<CancellationToken.State> {

    private static final Logger LOGGER = LoggerFactory.getLogger(CancellationHooks.class);

    private final CancellationToken token;
    private final String taskName;
    /** In registration order, so hooks fire in the order they were added. */
    private final Queue<Hook> hooks = new ConcurrentLinkedQueue<>();

    /** Whether an abort of this execution has started running; see {@link #abortRan()}. */
    private volatile boolean abortRan;

    private boolean closed;

    /**
     * Creates the hooks of one execution and starts listening on its token.
     *
     * @param token the execution's cancellation token
     * @param taskName the task name used in diagnostics
     */
    CancellationHooks(CancellationToken token, String taskName) {
        this.token = checkNotNull(token, "token cannot be null");
        this.taskName = checkNotNull(taskName, "taskName cannot be null");
        token.addStateListener(this);
    }

    /** Fire on the registering thread without making this abort visible to a broadcaster. */
    void abortNow(AutoCloseable abort) {
        checkOpen();
        new Abort(abort).fire();
    }

    /**
     * Registers {@code abort} to be closed once on cancellation. The caller re-reads the token
     * afterwards and fires the returned registration itself when the token already committed.
     *
     * @param abort the resource whose {@code close()} aborts the guarded call
     * @return the registration, armed
     */
    Abort addAbort(AutoCloseable abort) {
        return add(new Abort(abort));
    }

    /**
     * Opens a wait window for the calling thread. The caller re-reads the token afterwards and
     * must close the window before its adapter call returns.
     *
     * @return the window, waiting
     */
    WaitWindow openWindow() {
        return add(new WaitWindow(Thread.currentThread()));
    }

    /**
     * Whether an {@link Checkpoints#onCancellation} abort of this execution has started running.
     * Read on the execution's thread to choose the level of a late failure; a stale {@code false}
     * only logs that failure at warn level.
     */
    boolean abortRan() {
        return abortRan;
    }

    /** Execution exit: disarms every hook still registered and stops listening. Idempotent. */
    void close() {
        if (closed) {
            return;
        }
        closed = true;
        token.removeStateListener(this);
        for (Hook hook : hooks) {
            hook.disarm();
        }
        hooks.clear();
    }

    /** Test probe: the number of hooks still registered, to check that exit releases them. */
    @VisibleForTesting
    int registeredHookCount() {
        return hooks.size();
    }

    private void checkOpen() {
        checkState(!closed, "the execution of task '%s' has already exited", taskName);
    }

    private <H extends Hook> H add(H hook) {
        checkOpen();
        hooks.add(hook);
        return hook;
    }

    /** A competing rollback can still reach armed aborts without sending a wait-window interrupt. */
    void firePendingAborts() {
        for (Hook hook : hooks) {
            if (hook instanceof Abort) {
                hook.fireOnCommit();
            }
        }
    }

    @Override
    public void accept(CancellationToken.State state) {
        if (!state.shouldInterruptCurrentThread()) {
            return;
        }
        for (Hook hook : hooks) {
            /* Isolated per hook: one failed delivery (Thread.interrupt() throwing SecurityException)
             * must not keep the remaining hooks of this execution from firing. */
            try {
                hook.fireOnCommit();
            } catch (Throwable failure) {
                token.rememberCancellationFailure();
                try {
                    LOGGER.warn(
                            "cancellation hook of task '{}' failed with {}",
                            taskName,
                            failure.getClass().getName());
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** One registered reaction to the execution's cancellation. */
    interface Hook {
        /** Reacts to the cancellation; at most once over the hook's lifetime, on any thread. */
        void fireOnCommit();

        /** Prevents any later {@link #fireOnCommit()}; called at execution exit. */
        void disarm();
    }

    /** An {@link Checkpoints#onCancellation} registration. */
    final class Abort implements Hook, Checkpoints.Registration {
        private static final int ARMED = 0;
        private static final int FIRED = 1;
        private static final int DISARMED = 2;

        private final AtomicInteger state = new AtomicInteger(ARMED);
        private final AutoCloseable abort;

        private Abort(AutoCloseable abort) {
            this.abort = abort;
        }

        @Override
        public void fireOnCommit() {
            fire(true);
        }

        // A task that registers after cancellation fires its own abort. That failure
        // cannot overwrite evidence from the caller that committed the token.
        void fire() {
            fire(false);
        }

        private void fire(boolean onCommit) {
            if (!state.compareAndSet(ARMED, FIRED)) {
                return;
            }
            hooks.remove(this);
            abortRan = true;
            try {
                abort.close();
            } catch (Throwable failure) {
                if (onCommit) {
                    token.rememberCancellationFailure();
                }
                try {
                    LOGGER.debug(
                            "cancellation abort of task '{}' failed with {}",
                            taskName,
                            failure.getClass().getName());
                } catch (Throwable ignored) {
                }
            }
        }

        @Override
        public void disarm() {
            state.compareAndSet(ARMED, DISARMED);
        }

        @Override
        public void close() {
            disarm();
            hooks.remove(this);
        }
    }

    /**
     * The interrupt window of one blocking adapter call.
     *
     * <p>States: {@code WAITING → DONE} when the adapter exits first, or {@code WAITING →
     * INTERRUPTING → INTERRUPTED} when cancellation fires first; both end states are final. {@link #fireOnCommit()} interrupts
     * the adapter's thread only after winning {@code WAITING → INTERRUPTING}, and {@link #close()}
     * waits out {@code INTERRUPTING} before returning. So an interrupt sent through a window lands
     * on the adapter's thread before that adapter call returns, and never reaches later code or a
     * later task on the same thread.
     */
    final class WaitWindow implements Hook, AutoCloseable {
        private static final int WAITING = 0;
        private static final int INTERRUPTING = 1;
        private static final int INTERRUPTED = 2;
        private static final int DONE = 3;

        private final AtomicInteger state = new AtomicInteger(WAITING);
        private final Thread waiter;

        private WaitWindow(Thread waiter) {
            this.waiter = waiter;
        }

        @Override
        public void fireOnCommit() {
            if (!state.compareAndSet(WAITING, INTERRUPTING)) {
                return;
            }
            try {
                waiter.interrupt();
            } finally {
                /* Published in finally: a delivery failure on this thread (Thread.interrupt()
                 * throwing SecurityException) must not leave close() waiting forever. */
                state.set(INTERRUPTED);
            }
        }

        @Override
        public void disarm() {
            state.compareAndSet(WAITING, DONE);
        }

        /** Closes the window on the adapter's thread; returns only once no interrupt is in flight. */
        @Override
        public void close() {
            if (!state.compareAndSet(WAITING, DONE)) {
                /* fireOnCommit() won the CAS: its interrupt is between INTERRUPTING and INTERRUPTED. Waiting
                 * here is what keeps that interrupt inside this adapter call. */
                while (state.get() == INTERRUPTING) {
                    Thread.yield();
                }
            }
            hooks.remove(this);
        }
    }
}
