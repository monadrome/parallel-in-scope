package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Ticker;
import java.util.concurrent.Callable;
import org.jspecify.annotations.Nullable;

/**
 * Executes a task with its scoped context, cancellation checkpoint, timing, and final observation.
 *
 * <p>{@link #call()} installs the task's {@link TaskExecutionContext} first, then marks the start,
 * runs the entry checkpoint and the user task code, and marks the end. It then restores the
 * previous task, or clears the binding if none was present. A nested inline execution observes
 * outer, task, outer.
 * Execution exit is published only after the user task code's {@code finally} has completed and its
 * captured execution reference has been released.
 *
 * @param <V> return value type
 */
final class ScopedCallable<V> implements Callable<V> {

    private static final Ticker TICKER = Ticker.systemTicker();

    private final TaskExecutionContext taskContext;

    // A skipped future releases this wrapper but its observation retains the task context.
    private ResolvedBindings inputs;
    private volatile @Nullable Callable<V> delegate;

    /** Creates a task wrapper from the batch context owned by one ParRuntime execution. */
    ScopedCallable(TaskExecutionContext taskContext, Callable<V> delegate) {
        this(taskContext, ResolvedBindings.EMPTY, delegate);
    }

    /** Holds the resolved inputs with the user code until execution or cancellation before entry. */
    ScopedCallable(TaskExecutionContext taskContext, ResolvedBindings inputs, Callable<V> delegate) {
        this.taskContext = checkNotNull(taskContext, "taskContext cannot be null");
        this.inputs = checkNotNull(inputs, "inputs cannot be null");
        this.delegate = checkNotNull(delegate, "delegate cannot be null");
    }

    @Override
    public V call() throws Exception {
        TaskExecutionContext previousTask = TaskExecutionContext.install(taskContext);

        try {
            taskContext.markStarted(TICKER.read());
            Checkpoints.checkpoint();
            return taskContext.callWithInputs(inputs, checkNotNull(delegate));
        } finally {
            releaseDelegate();
            taskContext.closeCancellationHooks();
            taskContext.markEnded(TICKER.read());
            ExecutionRecord record = taskContext.executionRecord();
            if (record != null) {
                record.exited();
            }
            TaskExecutionContext.restore(previousTask);
        }
    }

    /**
     * Permanently releases the user code and its inputs after the user's own finally has exited.
     * Also runs when the entry checkpoint prevents execution.
     */
    private void releaseDelegate() {
        inputs = ResolvedBindings.EMPTY;
        delegate = null;
    }

    /** Read the volatile delegate first to observe release of both the code and its inputs. */
    @VisibleForTesting
    boolean delegateReleased() {
        return delegate == null && inputs == ResolvedBindings.EMPTY;
    }

    /**
     * Returns a diagnostic string; the user task code renders as its class and identity hash,
     * since its own {@code toString} may be expensive, buggy, or leak data, and as "released"
     * once execution exit has permanently cleared the reference.
     */
    @Override
    public String toString() {
        Callable<V> taskCode = delegate;
        return "ScopedCallable{"
                + "taskName='"
                + taskContext.multiTaskContext().name()
                + '\''
                + ", delegate="
                + (taskCode == null ? "released" : ResultObjects.render(taskCode, this))
                + ", taskIndex="
                + taskContext.taskIndex()
                + ", submitTime="
                + taskContext.submitTimeNanos()
                + ", startTime="
                + taskContext.startTimeNanos()
                + ", endTime="
                + taskContext.endTimeNanos()
                + '}';
    }
}
