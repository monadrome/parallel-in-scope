package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.collect.ImmutableMap;
import org.jspecify.annotations.Nullable;

/** Immutable terminal snapshot for a parallel task group. */
final class TaskGroupReport {
    private final TaskId.GroupRun groupId;
    private final String groupName;
    private final long startTimeNanos;
    private final long endTimeNanos;
    private final long deadlineNanos;
    private final ImmutableMap<String, TaskExitObservation<?>> members;
    private final @Nullable TaskExitObservation<?> terminal;
    private final ScopeTermination termination;

    TaskGroupReport(
            TaskId.GroupRun groupId,
            String groupName,
            long startTimeNanos,
            long endTimeNanos,
            long deadlineNanos,
            ImmutableMap<String, TaskExitObservation<?>> members,
            @Nullable TaskExitObservation<?> terminal,
            ScopeTermination termination) {
        this.groupId = checkNotNull(groupId, "groupId cannot be null");
        this.groupName = checkNotNull(groupName, "groupName cannot be null");
        this.startTimeNanos = startTimeNanos;
        this.endTimeNanos = endTimeNanos;
        this.deadlineNanos = deadlineNanos;
        this.members = members;
        this.terminal = terminal;
        this.termination = checkNotNull(termination, "termination cannot be null");
    }

    TaskId.GroupRun groupId() {
        return groupId;
    }

    String groupName() {
        return groupName;
    }

    long startTimeNanos() {
        return startTimeNanos;
    }

    long endTimeNanos() {
        return endTimeNanos;
    }

    long deadlineNanos() {
        return deadlineNanos;
    }

    /** Returns the shared three-state scope termination and its single primary outcome. */
    ScopeTermination termination() {
        return termination;
    }

    /** Returns the key name of the first failed member or terminal combine, or null if none failed. */
    @Nullable
    String failedTaskName() {
        return termination.failedTask();
    }

    /** Returns each member's terminal snapshot, keyed by registered member name. */
    ImmutableMap<String, TaskExitObservation<?>> members() {
        return members;
    }

    /**
     * Returns the terminal combine's snapshot, or null when the group declares no combine. A
     * combine cancelled before running never marks a start or end time, following the member
     * snapshot convention.
     */
    @Nullable
    TaskExitObservation<?> terminal() {
        return terminal;
    }
}
