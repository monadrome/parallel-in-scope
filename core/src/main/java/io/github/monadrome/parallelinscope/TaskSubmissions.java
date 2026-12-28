package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkState;

import com.alibaba.ttl.TransmittableThreadLocal.Transmitter;
import com.alibaba.ttl.spi.TtlWrapper;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;

/**
 * Captures TTL context and attaches lifecycle observations to prepared tasks.
 * Callers bind cancellation before handing the prepared futures to their executors.
 */
final class TaskSubmissions {

    private TaskSubmissions() {}

    /**
     * Wraps {@code callable} with {@link ScopedCallable} instrumentation and captures the current
     * thread's TTL context. Only one call can take the snapshot before replay. Competing and
     * subsequent calls fail with {@link IllegalStateException}.
     */
    static <V> Callable<V> wrapScoped(TaskExecutionContext taskContext, Callable<V> callable) {
        return wrapScoped(taskContext, ResolvedBindings.EMPTY, callable);
    }

    private static <V> Callable<V> wrapScoped(
            TaskExecutionContext taskContext, ResolvedBindings inputs, Callable<V> callable) {
        return new CapturedTask<>(new ScopedCallable<>(taskContext, inputs, callable));
    }

    /** Prepares a scoped task without application inputs. */
    static <V> ExecutionPhaseHintFuture<V> prepare(TaskExecutionContext taskContext, Callable<V> callable) {
        return prepare(taskContext, ResolvedBindings.EMPTY, callable);
    }

    /**
     * Prepares one scoped task as an {@link ExecutionPhaseHintFuture}. The returned future is not
     * running yet; the caller decides when and where to submit it. Its {@link TaskObservation} is
     * attached here, so every later {@code Task} view of the future exposes the same observation
     * future.
     *
     * @param taskContext per-task execution context carrying the batch and task index
     * @param inputs resolved application inputs visible only after the entry checkpoint
     * @param callable user task
     * @return the prepared future, still in {@code SUBMITTED} phase
     */
    static <V> ExecutionPhaseHintFuture<V> prepare(
            TaskExecutionContext taskContext, ResolvedBindings inputs, Callable<V> callable) {
        ExecutionPhaseHintFuture<V> future = ExecutionPhaseHintFuture.create(
                wrapScoped(taskContext, inputs, callable),
                taskContext.executionRecord(),
                taskContext::cancellationAbortRan);
        future.observation(TaskObservation.forTask(taskContext, future));
        return future;
    }

    /**
     * Relays one independently captured TTL snapshot around a scoped task.
     *
     * @param <V> the task result type
     */
    private static final class CapturedTask<V> implements Callable<V>, TtlWrapper<Callable<V>> {
        private final ScopedCallable<V> task;
        private final AtomicReference<@Nullable Object> captured = new AtomicReference<>(Transmitter.capture());

        private CapturedTask(ScopedCallable<V> task) {
            this.task = task;
        }

        @Override
        public V call() throws Exception {
            Object snapshot = captured.getAndSet(null);
            checkState(snapshot != null, "task context already consumed");
            return Transmitter.runCallableWithCaptured(snapshot, task);
        }

        @Override
        public Callable<V> unwrap() {
            return task;
        }
    }
}
