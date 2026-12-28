package io.github.monadrome.parallelinscope;

import java.util.Objects;
import java.util.concurrent.Callable;
import org.jspecify.annotations.Nullable;

/** Per-task state for one task of a multi-task unit — a batch element or a task-group member. */
final class TaskExecutionContext {

    private static final ThreadLocal<@Nullable TaskExecutionContext> CURRENT = new ThreadLocal<>();

    private final MultiTaskContext multiTaskContext;
    private final int taskIndex;
    private final long submitTimeNanos;
    private final @Nullable ExecutionRecord executionRecord;

    private @Nullable Long handoffTimeNanos;
    private volatile long startTimeNanos;
    private volatile long endTimeNanos;

    /** Only accessed by the execution thread, while installed as current. */
    private ResolvedBindings resolvedBindings = ResolvedBindings.EMPTY;

    /** Created on first use by the execution's own thread; read by other threads only through hooks. */
    private @Nullable CancellationHooks cancellationHooks;

    /** Set at execution exit if any abort ran; read by the runner when it logs a late failure. */
    private volatile boolean cancellationAbortRan;

    TaskExecutionContext(MultiTaskContext multiTaskContext, int taskIndex, long submitTimeNanos) {
        this(multiTaskContext, taskIndex, submitTimeNanos, null);
    }

    /**
     * Creates a context carrying the task execution slot registered with the submission's shared
     * completion tracker; {@code null} denotes a task prepared outside a tracked submission.
     */
    TaskExecutionContext(
            MultiTaskContext multiTaskContext,
            int taskIndex,
            long submitTimeNanos,
            @Nullable ExecutionRecord executionRecord) {
        this.multiTaskContext = Objects.requireNonNull(multiTaskContext, "multiTaskContext cannot be null");
        Validation.requireNonNegative(taskIndex, "taskIndex");
        this.taskIndex = taskIndex;
        this.submitTimeNanos = submitTimeNanos;
        this.executionRecord = executionRecord;
    }

    MultiTaskContext multiTaskContext() {
        return multiTaskContext;
    }

    /** Returns the stable index of this task's input element within its batch. */
    int taskIndex() {
        return taskIndex;
    }

    long submitTimeNanos() {
        return submitTimeNanos;
    }

    /** The execution exit slot of this task, or null when the submission is not tracked. */
    @Nullable
    ExecutionRecord executionRecord() {
        return executionRecord;
    }

    /** Records one optional reading before passing the prepared task to its executor. */
    void markHandoff() {
        if (multiTaskContext.timingsEnabled()) {
            handoffTimeNanos = System.nanoTime();
        }
    }

    /** Returns the optional executor handoff reading for a started task. */
    @Nullable
    Long handoffTimeNanos() {
        return handoffTimeNanos;
    }

    long startTimeNanos() {
        return startTimeNanos;
    }

    long endTimeNanos() {
        return endTimeNanos;
    }

    long executionTimeNanos() {
        return endTimeNanos - startTimeNanos;
    }

    long waitTimeNanos() {
        return startTimeNanos - submitTimeNanos;
    }

    long totalTimeNanos() {
        return endTimeNanos - submitTimeNanos;
    }

    /** Returns the task currently executing on this thread, or null outside a scoped task. */
    static @Nullable TaskExecutionContext current() {
        return CURRENT.get();
    }

    /** The inputs visible while this execution runs its user code. */
    ResolvedBindings resolvedBindings() {
        return resolvedBindings;
    }

    /**
     * Exposes inputs only while the installed task runs user code, including its cleanup.
     * Observations can retain this context after exit, so clear the bindings before publication.
     */
    <V> V callWithInputs(ResolvedBindings inputs, Callable<V> action) throws Exception {
        if (inputs == ResolvedBindings.EMPTY) {
            return action.call();
        }
        resolvedBindings = inputs;
        try {
            return action.call();
        } finally {
            resolvedBindings = ResolvedBindings.EMPTY;
        }
    }

    /** Installs this task as current and returns the task it replaced. */
    static @Nullable TaskExecutionContext install(TaskExecutionContext context) {
        TaskExecutionContext previous = CURRENT.get();
        CURRENT.set(context);
        return previous;
    }

    /** Restores a task previously returned from {@link #install(TaskExecutionContext)}. */
    static void restore(@Nullable TaskExecutionContext context) {
        if (context == null) CURRENT.remove();
        else CURRENT.set(context);
    }

    void markStarted(long timeNanos) {
        startTimeNanos = timeNanos;
    }

    void markEnded(long timeNanos) {
        endTimeNanos = timeNanos;
    }

    /**
     * Returns this execution's cancellation hooks, creating them on first use. Call only on the
     * execution's own thread while it runs.
     */
    CancellationHooks cancellationHooks() {
        CancellationHooks hooks = cancellationHooks;
        if (hooks == null) {
            hooks = new CancellationHooks(multiTaskContext.cancellationToken(), multiTaskContext.name());
            cancellationHooks = hooks;
        }
        return hooks;
    }

    /**
     * Execution exit: disarms every cancellation hook still registered and stops listening on the
     * token, so no abort of this execution runs afterwards. Call on the execution's own thread.
     */
    void closeCancellationHooks() {
        CancellationHooks hooks = cancellationHooks;
        if (hooks != null) {
            hooks.close();
            if (hooks.abortRan()) {
                cancellationAbortRan = true;
            }
        }
    }

    /**
     * Whether an {@link Checkpoints#onCancellation} abort of this execution ran; valid once the
     * execution has exited. Only selects the log level of a late failure.
     */
    boolean cancellationAbortRan() {
        return cancellationAbortRan;
    }
}
