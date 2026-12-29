package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;

import com.google.common.base.Joiner;
import com.google.common.base.Verify;
import com.google.common.collect.ImmutableMap;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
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
    // Keep only the group facts. The convergence report also holds interim member observations.
    private final TaskId.GroupRun groupId;
    private final String groupName;
    private final long startTimeNanos;
    private final long endTimeNanos;
    private final long deadlineNanos;
    private final ScopeTermination termination;

    private final ImmutableMap<String, ImmediateResult<?>> results;
    private final ImmutableMap<TaskKey<?>, ImmediateResult<?>> keyedResults;
    private final ImmutableMap<String, TaskExitObservation<?>> members;
    private final ImmediateResult<GroupValues> values;
    private final @Nullable ImmediateResult<R> terminalResult;
    private final @Nullable TaskExitObservation<?> terminal;
    private final ImmutableMap<String, Integer> unexitedExecutions;

    TaskGroupResult(
            TaskGroupReport report,
            ImmutableMap<String, ImmediateResult<?>> results,
            ImmutableMap<TaskKey<?>, ImmediateResult<?>> keyedResults,
            ImmutableMap<String, TaskExitObservation<?>> members,
            ImmediateResult<GroupValues> values,
            @Nullable ImmediateResult<R> terminalResult,
            @Nullable TaskExitObservation<?> terminal,
            Map<String, Integer> unexitedExecutions) {
        this.groupId = report.groupId();
        this.groupName = report.groupName();
        this.startTimeNanos = report.startTimeNanos();
        this.endTimeNanos = report.endTimeNanos();
        this.deadlineNanos = report.deadlineNanos();
        this.termination = report.termination();

        this.results = results;
        this.keyedResults = keyedResults;
        this.members = members;
        this.values = values;
        this.terminalResult = terminalResult;
        this.terminal = terminal;
        this.unexitedExecutions = ImmutableMap.copyOf(unexitedExecutions);
    }

    /**
     * The identity of this group run, unique within the process: two runs of the same declaration,
     * or two groups with the same name, never share one. It is the {@code groupId} of the group's
     * own completion summary, and it is never equal to any member's {@code unitId}: a group run is
     * not a task unit and the two identity spaces do not convert.
     *
     * @return the process-local identity shared with this run's group summary
     */
    public TaskId.GroupRun groupId() {
        return groupId;
    }

    /**
     * The name the group was declared with; not unique, use {@link #groupId()} for identity.
     *
     * @return the diagnostic name, which other group runs can reuse
     */
    public String groupName() {
        return groupName;
    }

    /**
     * The {@link System#nanoTime()} reading taken when the run was admitted, before any member was
     * prepared. Compare it only with other {@code nanoTime} readings of this process, such as
     * {@link #endTimeNanos()} and the members' submit times.
     *
     * @return the admission reading in nanoseconds, before member preparation
     */
    public long startTimeNanos() {
        return startTimeNanos;
    }

    /**
     * The {@link System#nanoTime()} reading taken when the group converged on its outcome: every
     * member and the combine had a terminal result. Result convergence is independent of task execution
     * exit; see {@link #executionExitConfirmed()}.
     *
     * @return the convergence reading in nanoseconds, independent of execution exit
     */
    public long endTimeNanos() {
        return endTimeNanos;
    }

    /**
     * Returns the group's finite deadline in nanoseconds on the execution's monotonic clock.
     * A group inherits its enclosing deadline if it has no timeout of its own. When both apply,
     * the earlier deadline wins. Compare deadlines only within the same clock domain.
     *
     * @return the effective deadline after applying any enclosing budget
     */
    public long deadlineNanos() {
        return deadlineNanos;
    }

    /**
     * Returns the shared three-state logical termination of this group scope.
     *
     * @return the overall outcome, including the declared combine if present
     */
    public ScopeTermination termination() {
        return termination;
    }

    /**
     * The name of the first task recorded as failed, or null when none failed.
     *
     * <p>The name may be the terminal combine's rather than a member's: a combine failure is
     * recorded here like a member failure, but the combine is not a key of {@link #results()} or
     * {@link #members()}. Read the failed task's result through {@link #failedTaskResult()}, which
     * covers both, and its observation through {@link #members()} or {@link #terminal()}
     * accordingly.
     *
     * @return the first failed name in declaration order, with the combine last, or null if none failed
     */
    public @Nullable String failedTaskName() {
        return termination.failedTask();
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
        String name = termination.failedTask();
        if (name == null) {
            return Optional.empty();
        }
        ImmediateResult<?> member = results.get(name);
        if (member != null) {
            return Optional.of(member);
        }
        return Optional.of(Verify.verifyNotNull(terminalResult, "a recorded failed task is a member or the combine"));
    }

    /**
     * Every member's terminal result, in declaration order. The combine is separate.
     *
     * @return the outcomes keyed by member name, excluding the combine
     */
    public ImmutableMap<String, ImmediateResult<?>> results() {
        return results;
    }

    /**
     * Available final member observations; an absent entry was not confirmed before return.
     *
     * @return the member observations confirmed by return time, keyed by name
     */
    public ImmutableMap<String, TaskExitObservation<?>> members() {
        return members;
    }

    /**
     * Final combine observation, or null if absent or not published before return.
     *
     * @return the combine observation, or {@code null} when unavailable or undeclared
     */
    public @Nullable TaskExitObservation<?> terminal() {
        return terminal;
    }

    /**
     * Whether every direct task execution — each member's and the combine's — had exited, or was
     * atomically prevented from starting, when {@code runAll} returned. A cancelled member's result
     * can be terminal while its execution is still unwinding, so check this before releasing a resource
     * the executions share. Executions of nested calls made inside them are not covered. An adopted member
     * occupies one exit slot connected as already run: confirmation also means every adopted source settled.
     * It does not wait for asynchronous resource cleanup owned by the source's own pipeline, including a
     * ClosingFuture pipeline whose finishToFuture result has already settled.
     *
     * @return {@code true} if no direct execution had an unconfirmed exit at return
     */
    public boolean executionExitConfirmed() {
        return unexitedExecutions.isEmpty();
    }

    /**
     * The direct task executions whose exit was not confirmed when {@code runAll} returned, counted by
     * task name; empty exactly when {@link #executionExitConfirmed()} is true. A source that
     * ignores cancellation keeps its adopted member's slot waiting and is counted here under the
     * member's declared name.
     *
     * @return a frozen count by task name, empty when all direct exits were confirmed
     */
    public ImmutableMap<String, Integer> unexitedExecutions() {
        return unexitedExecutions;
    }

    /**
     * All member values on group success; failure includes failure of the declared combine.
     *
     * @return the member values on success or the group's failure or cancellation
     */
    public ImmediateResult<GroupValues> valuesResult() {
        return values;
    }

    /**
     * Null means no combine was declared. A successful null value has a present result container.
     *
     * @return the combine outcome, or {@code null} only when no combine was declared
     */
    public @Nullable ImmediateResult<R> terminalResult() {
        return terminalResult;
    }

    /**
     * The terminal result of the member at a declaration position, untyped. The combine has no
     * position; read it through {@link #terminalResult()}.
     *
     * @param index the zero-based member index in declaration order
     * @return the outcome at that position, including a failure or cancellation
     * @throws IndexOutOfBoundsException if {@code index} is negative or not less than the member
     *     count
     */
    public ImmediateResult<?> resultAt(int index) {
        checkIndex(index);
        return results.values().asList().get(index);
    }

    /**
     * The terminal result of the named member, untyped.
     *
     * @param name the declared member name
     * @return the member outcome for that name, regardless of group success
     * @throws NullPointerException if {@code name} is null
     * @throws IllegalArgumentException if no member was declared with that name
     */
    public ImmediateResult<?> resultOf(String name) {
        checkNotNull(name, "name cannot be null");
        ImmediateResult<?> result = results.get(name);
        checkArgument(result != null, "no member named '%s'", name);
        return result;
    }

    /**
     * Reads a member's or terminal combine's frozen result using its exact declaration key.
     * Successful, failed, and cancelled tasks are all readable; this method never waits.
     *
     * @param <T> the result type declared by the key
     * @param key the original member or combine key, matched by identity
     * @return the frozen outcome with the key's declared type
     * @throws NullPointerException if the key is null
     * @throws IllegalArgumentException if the key was not declared in this group
     */
    public <T> ImmediateResult<T> resultOf(TaskKey<T> key) {
        checkNotNull(key, "key cannot be null");
        ImmediateResult<?> result = keyedResults.get(key);
        checkArgument(result != null, "no task declared with task key '%s'", key);
        return cast(Verify.verifyNotNull(result));
    }

    /**
     * Reads successful group values; rethrows unchecked failures and wraps checked failures.
     *
     * @return the member values in declaration order
     * @throws CompletionException wrapping the recorded failure when it is checked
     * @throws CancellationException when the group did not succeed and no task recorded a failure
     */
    public GroupValues valuesOrThrow() {
        orThrow();
        try {
            return Verify.verifyNotNull(values.valueOrThrow());
        } catch (ExecutionException impossible) {
            throw new AssertionError("successful group values cannot fail", impossible);
        }
    }

    /**
     * Reads the successful combine value, including null; requires a declared combine.
     *
     * @return the terminal value, possibly null
     * @throws IllegalStateException if no combine was declared
     * @throws CompletionException wrapping the recorded failure when it is checked
     * @throws CancellationException when the group did not succeed and no task recorded a failure
     */
    public @Nullable R terminalValueOrThrow() {
        ImmediateResult<R> result = terminalResult;
        checkState(result != null, "group '%s' declares no combine; use valuesOrThrow()", groupName());
        orThrow();
        try {
            return Verify.verifyNotNull(result).valueOrThrow();
        } catch (ExecutionException impossible) {
            throw new AssertionError("successful terminal result cannot fail", impossible);
        }
    }

    /**
     * Returns this result on group success. A cancelled group throws {@link CancellationException}.
     * A failed group rethrows the recorded member or combine failure as-is when unchecked and wraps
     * a checked failure in {@link CompletionException}. {@link TaskBatchResult#orThrow()} and
     * {@link BatchCombinedResult#orThrow()} apply the same wrapping to checked failures.
     *
     * @return this result
     * @throws CompletionException wrapping the recorded failure when it is checked
     * @throws CancellationException when the group was cancelled
     */
    @CanIgnoreReturnValue
    public TaskGroupResult<R> orThrow() {
        if (termination().successful()) {
            return this;
        }
        Throwable failure = termination.failure();
        if (failure != null) {
            throw TaskBatchResult.selectedFailure(
                    failure, "task group '" + groupName() + "' failed in '" + failedTaskName() + "'");
        }
        Throwable cancellation = values.throwable();
        if (cancellation instanceof CancellationException) throw (CancellationException) cancellation;
        throw new CancellationException(
                "task group '" + groupName() + "' ended with " + termination().diagnosticName());
    }

    /**
     * Counts task-level termination branches for members and the optional combine.
     *
     * @return counts by outcome for members and any declared combine
     */
    public ImmutableMap<TaskTermination.Kind, Integer> terminationKindCounts() {
        // The key map includes the terminal combine when present. The name map contains only members.
        return TaskBatchResult.countTerminations(termination().successful(), keyedResults.values());
    }

    /**
     * A one-line summary for logs: the {@link #terminationKindCounts()}, the scope termination,
     * and the failed task's name when one was recorded, as in {@code SUCCESS:1,FAILED:1 |
     * termination=FAILED, failedTask=load}. The format is diagnostic, not a parsing contract.
     *
     * @return a one-line summary including the scope outcome and any recorded failed task
     */
    public String reportString() {
        StringBuilder text =
                new StringBuilder(Joiner.on(',').withKeyValueSeparator(':').join(terminationKindCounts()));
        text.append(" | termination=").append(termination().kind());
        if (failedTaskName() != null) text.append(", failedTask=").append(failedTaskName());
        return text.toString();
    }

    private void checkIndex(int index) {
        if (index < 0 || index >= results.size()) {
            throw new IndexOutOfBoundsException(
                    "index " + index + " is out of bounds for a group with " + results.size() + " members");
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> ImmediateResult<T> cast(ImmediateResult<?> result) {
        return (ImmediateResult<T>) result;
    }
}
