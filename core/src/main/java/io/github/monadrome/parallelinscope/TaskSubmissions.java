package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkState;

import com.alibaba.ttl.TransmittableThreadLocal.Transmitter;
import com.alibaba.ttl.spi.TtlWrapper;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;

/**
 * Prepares scoped tasks and hands them to executors under their submission policy.
 *
 * <p>Preparation captures TTL context and attaches lifecycle observations without running user
 * code. Submission installs only the unit's enqueue policy; executor handoff failures are recorded
 * without entering user code. Callers own cancellation binding and the choice of submission order.
 */
final class TaskSubmissions {

    private TaskSubmissions() {}

    /**
     * Wraps {@code callable} with {@link ScopedCallable} instrumentation and captures the current
     * thread's TTL context for replay on the worker thread.
     */
    static <V> Callable<V> wrapScoped(TaskExecutionContext taskContext, Callable<V> callable) {
        return new CapturedTask<>(new ScopedCallable<>(taskContext, callable));
    }

    /**
     * Prepares one scoped task as an {@link ExecutionPhaseHintFuture}. The returned future is not
     * running yet; the caller decides when and where to submit it. Its {@link TaskObservation} is
     * attached here, so every later {@code Task} view of the future exposes the same observation
     * future.
     *
     * @param taskContext per-task execution context carrying the batch and task index
     * @param callable user task
     * @return the prepared future, still in {@code SUBMITTED} phase
     */
    static <V> ExecutionPhaseHintFuture<V> prepare(TaskExecutionContext taskContext, Callable<V> callable) {
        ExecutionPhaseHintFuture<V> future = ExecutionPhaseHintFuture.create(
                wrapScoped(taskContext, callable), taskContext.executionRecord(), taskContext::cancellationAbortRan);
        future.observation(TaskObservation.forTask(taskContext, future));
        return future;
    }

    /**
     * Submits a prepared future to {@code executor} with the unit's {@link SubmissionScope}
     * installed, so enqueue policies see the submitting unit. A rejection fails the future with a
     * {@link SubmissionException} without running user code.
     *
     * <p>The scope installed here covers the submission only. An executor that runs the task inside
     * {@code execute()} would otherwise leave it installed around the execution as well, which {@link
     * ExecutionPhaseHintFuture#run()} undoes.
     */
    static void submitScoped(ExecutionPhaseHintFuture<?> future, MultiTaskContext unit, Executor executor) {
        MultiTaskContext previous = SubmissionScope.install(unit);
        try {
            future.submitPrepared(executor);
        } finally {
            SubmissionScope.restore(previous);
        }
    }

    /**
     * Relays one independently captured TTL snapshot around a scoped task. The first call takes
     * the snapshot before replay. Concurrent and later calls fail with {@link IllegalStateException}.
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
