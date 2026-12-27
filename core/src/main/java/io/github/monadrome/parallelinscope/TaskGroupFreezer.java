package io.github.monadrome.parallelinscope;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import io.github.monadrome.parallelinscope.TaskGroup.MemberState;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import org.jspecify.annotations.Nullable;

/** Samples only published observations. No wait or cancellation can originate from a result. */
final class TaskGroupFreezer {
    private TaskGroupFreezer() {}

    /** Assembles the caller's snapshot after cleanup, sampling only observations already published. */
    static <R> TaskGroupResult<R> freeze(
            TaskGroupReport report,
            ImmutableList<String> names,
            ImmutableList<MemberState> orderedMembers,
            @Nullable MemberState terminal,
            ListenableFuture<GroupValues> values,
            ExecutionExitTracker executionExit) {
        ImmutableMap.Builder<String, ImmediateResult<?>> results =
                ImmutableMap.builderWithExpectedSize(orderedMembers.size());
        ImmutableMap.Builder<TaskKey<?>, ImmediateResult<?>> keyedResults =
                ImmutableMap.builderWithExpectedSize(orderedMembers.size() + (terminal == null ? 0 : 1));
        ImmutableMap.Builder<String, TaskExitObservation<?>> observations =
                ImmutableMap.builderWithExpectedSize(orderedMembers.size());
        for (MemberState member : orderedMembers) {
            ImmediateResult<Object> immediate = member.freezeResult();
            results.put(member.name, immediate);
            keyedResults.put(member.key, immediate);
            TaskExitObservation<?> observed =
                    ScopeExit.published(member.view.observationView(), immediate, "member observation cannot fail");
            if (observed != null) {
                observations.put(member.name, observed);
            }
        }
        ImmediateResult<GroupValues> frozenValues = freezeValues(report, values);
        Map<String, Integer> unfinished = executionExit.unexitedExecutionSummary();
        ImmediateResult<R> terminalResult = terminal == null ? null : castResult(terminal.freezeResult());
        if (terminal != null) {
            keyedResults.put(terminal.key, com.google.common.base.Verify.verifyNotNull(terminalResult));
        }
        return new TaskGroupResult<>(
                report,
                names,
                results.build(),
                keyedResults.build(),
                observations.build(),
                frozenValues,
                terminalResult,
                terminal == null
                        ? null
                        : ScopeExit.published(
                                terminal.view.observationView(),
                                com.google.common.base.Verify.verifyNotNull(terminalResult),
                                "member observation cannot fail"),
                unfinished);
    }

    private static ImmediateResult<GroupValues> freezeValues(
            TaskGroupReport report, ListenableFuture<GroupValues> values) {
        ScopeTermination scope = report.termination();
        if (scope.successful()) {
            try {
                return ImmediateResult.succeeded(Futures.getDone(values));
            } catch (ExecutionException impossible) {
                throw new AssertionError("successful group values cannot fail", impossible);
            }
        }
        if (scope.kind() == ScopeTermination.Kind.FAILED) {
            return ImmediateResult.failed(com.google.common.base.Verify.verifyNotNull(scope.failureCause()));
        }
        CancellationReason reason = com.google.common.base.Verify.verifyNotNull(scope.cancellationReason());
        return ImmediateResult.cancelled(
                reason,
                new LeanCancellationException("task group '" + report.groupName() + "' ended with " + reason.kind()));
    }

    @SuppressWarnings("unchecked")
    private static <T> ImmediateResult<T> castResult(ImmediateResult<?> result) {
        return (ImmediateResult<T>) result;
    }
}
