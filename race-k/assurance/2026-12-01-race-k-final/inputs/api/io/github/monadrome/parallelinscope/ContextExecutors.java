package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import com.alibaba.ttl.TransmittableThreadLocal.Transmitter;
import java.util.concurrent.Executor;

/**
 * Executors that preserve a selected Alibaba TransmittableThreadLocal (TTL) context while retaining
 * direct execution.
 *
 * <p>{@link #directContextExecutor()} captures the TTL context at each {@link Executor#execute(Runnable)} call.
 * Each command then runs synchronously on the calling thread, with that call's context installed for
 * the command and the caller's context restored afterwards. This is the general-purpose direct
 * executor and can be reused by unrelated requests.
 *
 * <p>For callbacks whose context belongs to registration rather than execution, use
 * {@link #registrationContextExecutor()}. A Guava {@code ListenableFuture} listener is one such
 * case: its executor may be called later by the future's completion thread.
 *
 * <p>Capture/replay/restore restores the TTL bindings, not the deep state of values held by those
 * bindings. A mutable value returned by {@code TransmittableThreadLocal.get()} can still be shared and
 * changed by a command when the TTL copier keeps the same reference. Use immutable or copy-on-write
 * context values, or configure a copier that makes an appropriate deep copy when isolation is required.
 *
 * <p>{@link #registrationContextExecutor()} captures once when it is created and replays that fixed
 * snapshot for every command. It is intended for a listener or callback group that belongs to one
 * registration context; create a separate instance for each such context.
 */
public final class ContextExecutors {

    /**
     * Returns a reusable direct executor that captures the calling context for each command.
     *
     * <p>This is the default context-propagating direct executor. It does not retain the context of
     * the thread that created it. A configured TTL copier runs once per command, and the command's
     * entry context is restored afterwards.
     *
     * @return an executor that always runs commands inline and restores the caller's context
     */
    public static Executor directContextExecutor() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Creates a direct executor bound to the current thread's TTL context.
     *
     * <p>Each command replays this creation-time snapshot and restores the execution thread's entry
     * context afterwards. Use this when commands belong to the context that registered or created
     * the executor, such as a group of Future listeners. Do not share one instance across unrelated
     * request contexts.
     *
     * @return an executor that replays the creation-time context for every command
     */
    public static Executor registrationContextExecutor() {
        throw new UnsupportedOperationException("sanitized API view");
    }
}
