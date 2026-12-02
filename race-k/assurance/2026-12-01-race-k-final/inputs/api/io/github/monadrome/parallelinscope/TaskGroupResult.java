package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;
import com.google.common.base.Joiner;
import com.google.common.base.Verify;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Maps;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import org.jspecify.annotations.Nullable;

/**
 * Frozen outcome, typed results, and available final observations of a synchronous group.
 *
 * <p>Accessors never wait. A terminal result can coexist with an execution still unwinding after
 * cancellation; executionExitConfirmed checks direct members, the combine, and adopted sources,
 * not nested children.
 * Nested calls must separately confirm exit before releasing resources their executions share. Missing
 * final observations are omitted, never filled with provisional end times.
 *
 * @param <R> terminal combine value, or Void when no combine was declared
 */
public final class TaskGroupResult<R> {

    /**
     * The identity of this group run, unique within the process: two runs of the same declaration,
     * or two groups with the same name, never share one. It is the {@code groupId} of the group's
     * own completion summary, and it is never equal to any member's {@code unitId}: a group run is
     * not a task unit and the two identity spaces do not convert.
     */
    public TaskId.GroupRun groupId() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * The name the group was declared with; not unique, use {@link #groupId()} for identity.
     */
    public String groupName() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * The {@link System#nanoTime()} reading taken when the run was admitted, before any member was
     * prepared. Compare it only with other {@code nanoTime} readings of this process, such as
     * {@link #endTimeNanos()} and the members' submit times.
     */
    public long startTimeNanos() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * The {@link System#nanoTime()} reading taken when the group converged on its outcome: every
     * member and the combine had a terminal result. Result convergence is independent of task execution
     * exit; see {@link #executionExitConfirmed()}.
     */
    public long endTimeNanos() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * The group's absolute deadline, the earlier of its own timeout and any enclosing deadline, in
     * the execution's monotonic clock domain. Compare it only with deadlines from the same clock
     * domain; it is not a wall-clock timestamp. {@link Long#MAX_VALUE} means no deadline.
     */
    public long deadlineNanos() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns the shared three-state logical termination of this group scope.
     */
    public ScopeTermination termination() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * The name of the first task recorded as failed, or null when none failed.
     *
     * <p>The name may be the terminal combine's rather than a member's: a combine failure is
     * recorded here like a member failure, but the combine is not a key of {@link #results()} or
     * {@link #members()}. Read the failed task's result through {@link #failedTaskResult()}, which
     * covers both, and its observation through {@link #members()} or {@link #terminal()}
     * accordingly.
     */
    @Nullable
    public String failedTaskName() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * The terminal result of the task recorded as failed, whether it is a plain member or the
     * terminal combine — which {@link #results()} does not contain.
     *
     * <p>Empty when no task recorded a failure. This queries the recorded failed task; a group
     * whose outcome is not {@code SUCCESS} for another reason (a deadline with no recorded failure,
     * a direct member cancellation) has no failed task to return.
     *
     * @return the failed task's result, or empty when no task recorded a failure
     */
    public Optional<ImmediateResult<?>> failedTaskResult() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Every member's terminal result, in declaration order. The combine is separate.
     */
    public Map<String, ImmediateResult<?>> results() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Available final member observations; an absent entry was not confirmed before return.
     */
    public Map<String, TaskExitObservation<?>> members() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Final combine observation, or null if absent or not published before return.
     */
    @Nullable
    public TaskExitObservation<?> terminal() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Whether every direct task execution — each member's and the combine's — had exited, or was
     * atomically prevented from starting, when {@code runAll} returned. A cancelled member's result
     * can be terminal while its execution is still unwinding, so check this before releasing a resource
     * the executions share. Executions of nested calls made inside them are not covered. An adopted member
     * occupies one exit slot connected as already run: confirmation also means every adopted source settled.
     * It does not wait for asynchronous resource cleanup owned by the source's own pipeline, including a
     * ClosingFuture pipeline whose finishToFuture result has already settled.
     */
    public boolean executionExitConfirmed() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * The direct task executions whose exit was not confirmed when {@code runAll} returned, counted by
     * task name; empty exactly when {@link #executionExitConfirmed()} is true. A source that
     * ignores cancellation keeps its adopted member's slot waiting and is counted here under the
     * member's declared name.
     */
    public Map<String, Integer> unexitedExecutions() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * All member values on group success; failure includes failure of the declared combine.
     */
    public ImmediateResult<GroupValues> valuesResult() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Null means no combine was declared. A successful null value has a present result container.
     */
    @Nullable
    public ImmediateResult<R> terminalResult() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * The terminal result of the member at a declaration position, untyped. The combine has no
     * position; read it through {@link #terminalResult()}.
     *
     * @throws IndexOutOfBoundsException if {@code index} is negative or not less than the member
     *     count
     */
    public ImmediateResult<?> resultAt(int index) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * The terminal result of the named member, untyped.
     *
     * @throws NullPointerException if {@code name} is null
     * @throws IllegalArgumentException if no member was declared with that name
     */
    public ImmediateResult<?> resultOf(String name) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Reads a member's or terminal combine's frozen result using its exact declaration key.
     * Successful, failed, and cancelled tasks are all readable; this method never waits.
     *
     * @throws NullPointerException if the key is null
     * @throws IllegalArgumentException if the key was not declared in this group
     */
    public <T> ImmediateResult<T> resultOf(TaskKey<T> key) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Reads successful group values; rethrows unchecked failures and wraps checked failures.
     *
     * @return the member values in declaration order
     * @throws CompletionException wrapping the recorded failure when it is checked
     * @throws CancellationException when the group did not succeed and no task recorded a failure
     */
    public GroupValues valuesOrThrow() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Reads the successful combine value, including null; requires a declared combine.
     *
     * @return the terminal value, possibly null
     * @throws IllegalStateException if no combine was declared
     * @throws CompletionException wrapping the recorded failure when it is checked
     * @throws CancellationException when the group did not succeed and no task recorded a failure
     */
    @Nullable
    public R terminalValueOrThrow() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns this result on group success; otherwise throws the recorded failure of a member or
     * the combine — as-is when unchecked, wrapped in {@link CompletionException} when checked — or
     * a {@link CancellationException} when no task recorded a failure. {@link
     * TaskBatchResult#orThrow()} and {@link BatchCombinedResult#orThrow()} follow the same rule.
     *
     * @return this result
     * @throws CompletionException wrapping the recorded failure when it is checked
     * @throws CancellationException when no task recorded a failure
     */
    @CanIgnoreReturnValue
    public TaskGroupResult<R> orThrow() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Counts task-level termination branches for members and the optional combine.
     */
    public Map<TaskTermination.Kind, Integer> terminationKindCounts() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * A one-line summary for logs: the {@link #terminationKindCounts()}, the scope termination,
     * and the failed task's name when one was recorded, as in {@code SUCCESS:1,FAILED:1 |
     * termination=FAILED, failedTask=load}. The format is diagnostic, not a parsing contract.
     */
    public String reportString() {
        throw new UnsupportedOperationException("sanitized API view");
    }
}
