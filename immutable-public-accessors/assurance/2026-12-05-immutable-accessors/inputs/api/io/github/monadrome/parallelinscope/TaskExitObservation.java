package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.base.Verify;
import java.time.Duration;
import org.jspecify.annotations.Nullable;

/**
 * Immutable telemetry snapshot published after a task's logical result is terminal and its execution
 * has exited or can never start. Synchronous batches expose available snapshots through
 * {@link TaskBatchResult#completions()}; groups expose them through {@link TaskGroupResult#members()}
 * and {@link TaskGroupResult#terminal()}.
 *
 * <p>Successful unary and batch observations, and successful observations published through {@link
 * TaskGroupResult#members()} and {@link TaskGroupResult#terminal()}, contain the actual value,
 * including null. Snapshots inside a {@link TaskGroupReport} do not embed member or combine values;
 * a group summary embeds its report instead. Terminations agree with the enclosing execution's
 * frozen results. A never-started task has zero start/end times and durations. Ticker readings may
 * otherwise be negative. Missing observations are represented explicitly by the enclosing result,
 * rather than by records with provisional end times.
 */
public final class TaskExitObservation<T> {

    
    
    
    
    
    
    
    
    
    

    

    

    

    

    

    

    /**
     * Returns the logical task name: the unit name on a unary or batch snapshot, the registered
     * member name in a group snapshot.
     */
    public String taskName() { throw new UnsupportedOperationException("sanitized"); }

    /**
     * Returns the stable identity of the task unit that owned this task, or null when no unit backs
     * the record.
     *
     * <p>A task that a unit admitted — a single task, a batch element, a group member, or a combine
     * — always carries one, and every element of one batch shares it. Each group member and
     * terminal combine has its own unit id. It is null on the two records no unit produces: a group
     * run's own summary, which carries {@link #groupId()} instead, and a derived fluent view, whose
     * task name is a name and not an identity.
     */
    public TaskId.@Nullable Unit unitId() { throw new UnsupportedOperationException("sanitized"); }

    /**
     * Returns the identity of the task-group run this record summarizes, or null on every record
     * that is not a group's own summary — see {@link TaskGroup#convergenceFuture()}.
     *
     * <p>A group run is not a task unit: it has no execution of its own, so its identity is never
     * returned by {@link #unitId()}.
     */
    public TaskId.@Nullable GroupRun groupId() { throw new UnsupportedOperationException("sanitized"); }

    /** Returns the stable index of this task's input element within its unit; zero for group members. */
    public int taskIndex() { throw new UnsupportedOperationException("sanitized"); }

    /**
     * Returns the ticker reading taken when the library prepared this task.
     *
     * <p>Every element of a batch is prepared together, before any element waits for a slot in the
     * {@code parallelism} window, and a batch's terminal combine is prepared with them. All members
     * and the terminal combine of one group run share the reading taken when the run starts. An
     * adopted group member is never handed to an executor: its start reading is taken when the group
     * connects to the adopted future, and its end reading when that future settles.
     */
    public long submitTimeNanos() { throw new UnsupportedOperationException("sanitized"); }

    /** Returns the ticker reading at execution start, or zero if the task never started. */
    public long startTimeNanos() { throw new UnsupportedOperationException("sanitized"); }

    /** Returns the ticker reading at execution exit, or zero if the task never started. */
    public long endTimeNanos() { throw new UnsupportedOperationException("sanitized"); }

    /**
     * Returns the immutable logical termination captured by this exit observation. A record read
     * from a batch or group result carries the same termination as the task's frozen {@link
     * ImmediateResult}: there is one attribution per task.
     */
    public TaskTermination<T> termination() { throw new UnsupportedOperationException("sanitized"); }

    /** Returns whether the task completed successfully, including with a null result. */
    public boolean successful() { throw new UnsupportedOperationException("sanitized"); }

    /**
     * Returns the value embedded in this record, which may be null even on success. Snapshots
     * inside a group report do not embed member or combine values; a group summary embeds its
     * report instead. Use {@link #successful()} or {@link #termination()}, not null, to classify
     * this record.
     */
    public @Nullable T result() { throw new UnsupportedOperationException("sanitized"); }

    /**
     * Returns the throwable recorded for this task, or null on success.
     *
     * <p>Every non-success termination can carry a throwable: the execution-thrown exception for
     * {@link FailureCause.Kind#USER_CODE_FAILURE} — including an {@link InterruptedException} or
     * {@link java.util.concurrent.CancellationException} the execution raised itself — and, for
     * cancellation-attributed endings such as {@link CancellationReason.Kind#DEADLINE_EXCEEDED} or
     * {@link CancellationReason.Kind#ABORTED_BY_FAIL_FAST}, normally a {@link
     * LeanCancellationException} naming the reason. Read {@link #successful()} or {@link
     * #termination()} for the verdict; this accessor carries the detail.
     */
    public @Nullable Throwable failure() { throw new UnsupportedOperationException("sanitized"); }

    /** Returns the execution duration, or zero if the task never started. */
    public Duration executionTime() { throw new UnsupportedOperationException("sanitized"); }

    /**
     * Returns the time from {@link #submitTimeNanos()} to execution start, or zero if the task never
     * started.
     *
     * <p>This is not executor queue time alone. It also includes a batch element's wait for a slot
     * in the {@code parallelism} window and a terminal combine's wait for the tasks it combines; for
     * an adopted group member it is the time until the group connected to the adopted future.
     */
    public Duration waitTime() { throw new UnsupportedOperationException("sanitized"); }

    /**
     * Returns the time from {@link #submitTimeNanos()} to execution exit, or zero if the task never
     * started.
     */
    public Duration totalTime() { throw new UnsupportedOperationException("sanitized"); }

    

    
}
