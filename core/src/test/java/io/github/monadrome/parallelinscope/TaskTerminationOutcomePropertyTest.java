package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.collect.Collections2;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Lists;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Properties of {@code design/task-termination-and-scope.md}. */
class TaskTerminationOutcomePropertyTest {
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @Test
    void theFirstFailedInputWinsInEverySettlementOrder() throws Exception {
        try (BatchQueueFixture fixture = new BatchQueueFixture()) {
            for (List<Integer> order : Collections2.permutations(ImmutableList.of(0, 1, 2))) {
                fixture.queue.reset();
                String input = order.toString();
                Exception first = new Exception();
                IllegalStateException last = new IllegalStateException();
                TaskBatch<Integer> batch = fixture.par.submitBatch(
                        BatchQueueFixture.INPUT.subList(0, 3),
                        i -> {
                            if (i == 0) {
                                PreparedStates.throwUnchecked(first);
                            } else if (i == 2) {
                                throw last;
                            }
                            return i;
                        },
                        BatchQueueFixture.OPTIONS.joinPolicy(JoinPolicy.AWAIT_ALL));
                for (int index : order) {
                    fixture.queue.accepted.get(index).run();
                    assertTrue(batch.results().get(index).isDone(), input);
                }
                assertTrue(batch.awaitExecutionExit(Duration.ZERO), input);
                TaskBatchResult<Integer> frozen = batch.finish();
                assertSame(first, frozen.termination().failure(), input);
                assertSame(frozen.results().get(0), frozen.failedTaskResult().orElse(null), input);
                assertSame(
                        first,
                        assertThrows(CompletionException.class, frozen::valuesOrThrow)
                                .getCause(),
                        input);
                assertSame(last, frozen.results().get(2).throwable(), input);
            }
        }
    }

    private enum Outcome {
        VALUE(TaskTermination.Kind.SUCCESS),
        CHECKED(TaskTermination.Kind.FAILED),
        UNCHECKED(TaskTermination.Kind.FAILED),
        ERROR(TaskTermination.Kind.FAILED),
        SELF_CANCEL(TaskTermination.Kind.FAILED),
        DIRECT(TaskTermination.Kind.CANCELLED),
        CASCADE(TaskTermination.Kind.CANCELLED);

        final TaskTermination.Kind kind;

        Outcome(TaskTermination.Kind kind) {
            this.kind = kind;
        }
    }

    @Test
    void scopeAndAggregateReadsRankTheSamePositionsDifferently() {
        for (int length = 0; length <= 4; length++) {
            for (List<Outcome> word :
                    Lists.cartesianProduct(Collections.nCopies(length, ImmutableList.copyOf(Outcome.values())))) {
                checkWord(word);
            }
        }
    }

    private static void checkWord(List<Outcome> word) {
        String input = word.toString();
        List<ImmediateResult<Object>> items = new ArrayList<>();
        List<Object> values = new ArrayList<>();
        List<Throwable> errors = new ArrayList<>();
        List<CancellationReason> reasons = new ArrayList<>();
        List<TaskTermination.Kind> kinds = new ArrayList<>();
        Map<TaskTermination.Kind, Integer> counts = new EnumMap<>(TaskTermination.Kind.class);
        // An exception's type, and even its identity, cannot distinguish these two branches.
        CancellationException shared = new CancellationException();
        for (int i = 0; i < word.size(); i++) {
            Outcome label = word.get(i);
            kinds.add(label.kind);
            counts.merge(label.kind, 1, Integer::sum);
            Object value = i % 2 == 0 ? null : new Object();
            values.add(value);
            Throwable error = null;
            CancellationReason reason = null;
            switch (label) {
                case CHECKED:
                    error = new Exception();
                    break;
                case UNCHECKED:
                    error = new IllegalStateException();
                    break;
                case ERROR:
                    error = new AssertionError();
                    break;
                case SELF_CANCEL:
                    error = shared;
                    break;
                case DIRECT:
                    reason = CancellationReason.cancelledByCaller("batch");
                    error = word.contains(Outcome.SELF_CANCEL) ? shared : new CancellationException();
                    break;
                case CASCADE:
                    reason = CancellationReason.abortedByFailFast("batch");
                    error = new CancellationException();
                    break;
                case VALUE:
                    break;
            }
            errors.add(error);
            reasons.add(reason);
            if (error == null) {
                items.add(ImmediateResult.succeeded(value));
            } else if (reason == null) {
                items.add(ImmediateResult.failed(FailureCause.userCodeFailure(error)));
            } else {
                items.add(ImmediateResult.cancelled(reason, error));
            }
        }
        TaskBatchResult<Object> result =
                new TaskBatchResult<>("batch", items, Collections.nCopies(items.size(), null), Collections.emptyMap());
        int failed = kinds.indexOf(TaskTermination.Kind.FAILED);
        int cancelled = kinds.indexOf(TaskTermination.Kind.CANCELLED);
        int direct = word.indexOf(Outcome.DIRECT);
        int scopeCancellation = direct >= 0 ? direct : cancelled;
        ScopeTermination scope = result.termination();
        assertEquals(counts, result.terminationKindCounts(), input);
        assertSame(
                failed < 0 ? null : items.get(failed), result.failedTaskResult().orElse(null), input);
        assertNull(scope.failedTask(), input);
        assertSame(failed < 0 ? null : errors.get(failed), scope.failure(), input);
        assertSame(
                failed >= 0 || scopeCancellation < 0 ? null : reasons.get(scopeCancellation),
                scope.cancellationReason(),
                input);
        if (failed >= 0) {
            assertEquals(ScopeTermination.Kind.FAILED, scope.kind(), input);
            assertSame(items.get(failed).failureCause(), scope.failureCause(), input);
            checkFailure(errors.get(failed), failed, result::orThrow, input);
            checkFailure(errors.get(failed), failed, result::valuesOrThrow, input);
        } else if (cancelled >= 0) {
            assertEquals(ScopeTermination.Kind.CANCELLED, scope.kind(), input);
            assertSame(errors.get(cancelled), assertThrows(CancellationException.class, result::orThrow, input), input);
            assertSame(
                    errors.get(cancelled),
                    assertThrows(CancellationException.class, result::valuesOrThrow, input),
                    input);
        } else {
            assertTrue(scope.successful(), input);
            assertSame(result, result.orThrow(), input);
            List<Object> actual = result.valuesOrThrow();
            assertEquals(values.size(), actual.size(), input);
            for (int i = 0; i < values.size(); i++) {
                assertSame(values.get(i), actual.get(i), input);
            }
        }
    }

    private static void checkFailure(Throwable error, int index, Executable read, String input) {
        if (error instanceof RuntimeException || error instanceof Error) {
            assertSame(error, assertThrows(error.getClass(), read, input), input);
        } else {
            CompletionException thrown = assertThrows(CompletionException.class, read, input);
            assertSame(error, thrown.getCause(), input);
            assertTrue(verifyNotNull(thrown.getMessage()).contains("batch"), input);
            assertTrue(verifyNotNull(thrown.getMessage()).contains("element " + index), input);
        }
    }

    @Test
    void factoriesKeepOnlyTheirOwnPayloadsForEveryReasonAndFailureKind() {
        for (CancellationReason reason : ImmutableList.of(
                CancellationReason.cancelledByCaller(), CancellationReason.cancelledByParentScope(),
                CancellationReason.deadlineExceeded(), CancellationReason.cancelledByMember("member"),
                CancellationReason.abortedByFailFast(), CancellationReason.quorumReached("race"))) {
            ScopeTermination cancelled = ScopeTermination.cancelled(reason);
            TerminationAssertions.assertScopeCancelled(cancelled, reason.kind());
            assertSame(reason, cancelled.cancellationReason());
            assertNull(cancelled.failedTask());
        }
        Throwable original = new IllegalStateException();
        for (FailureCause cause :
                ImmutableList.of(FailureCause.userCodeFailure(original), FailureCause.submissionRejected(original))) {
            for (String name : Arrays.asList(null, "task")) {
                ScopeTermination failed = ScopeTermination.failed(cause, name);
                TerminationAssertions.assertScopeFailed(failed, cause.kind());
                assertSame(cause, failed.failureCause());
                assertSame(original, failed.failure());
                assertEquals(name, failed.failedTask());
            }
        }
    }

    @Test
    void cancellationAttemptsOnTheViewNeverDecideTheSource() throws Exception {
        for (int outcome = 0; outcome < 3; outcome++) {
            for (boolean interrupt : List.of(false, true)) {
                var source = SettableFuture.create();
                var view = TaskObservation.readOnly(source);
                assertThat(view.cancel(interrupt)).isFalse();
                assertThat(source.isDone()).isFalse();
                assertThat(view.isDone()).isFalse();
                Object value = new Object();
                var error = new IllegalStateException();
                if (outcome == 0) source.set(value);
                else if (outcome == 1) source.setException(error);
                else source.cancel(false);
                assertThat(view.cancel(!interrupt)).isFalse();
                assertThat(view.isDone()).isTrue();
                assertThat(view.isCancelled()).isEqualTo(outcome == 2);
                if (outcome == 0) assertThat(Futures.getDone(view)).isSameAs(value);
                else if (outcome == 1)
                    assertThatThrownBy(() -> Futures.getDone(view))
                            .isInstanceOf(ExecutionException.class)
                            .hasCauseReference(error);
                else assertThatThrownBy(() -> Futures.getDone(view)).isInstanceOf(CancellationException.class);
            }
        }
    }

    @Test
    void brokenSnapshotTerminatesOnlyTheObservation() throws Exception {
        for (Throwable failure : List.of(new IllegalStateException("snapshot"), new AssertionError("snapshot"))) {
            for (int outcome = 0; outcome < 3; outcome++) {
                AtomicInteger calls = new AtomicInteger();
                var settle = SettableFuture.create();
                var view = TaskObservation.of(
                                () -> {
                                    calls.incrementAndGet();
                                    if (failure instanceof RuntimeException) throw (RuntimeException) failure;
                                    throw (Error) failure;
                                },
                                settle)
                        .view();
                assertThat(view.isDone()).isFalse();
                var original = new IllegalArgumentException("source");
                if (outcome == 0) settle.set("value");
                else if (outcome == 1) settle.setException(original);
                else settle.cancel(false);
                assertThat(calls).hasValue(1);
                assertThat(view.isDone()).isTrue();
                assertThatThrownBy(() -> Futures.getDone(view))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseReference(failure);
                if (outcome == 0) assertThat(Futures.getDone(settle)).isEqualTo("value");
                else if (outcome == 1)
                    assertThatThrownBy(() -> Futures.getDone(settle)).hasCauseReference(original);
                else assertThat(settle.isCancelled()).isTrue();
            }
        }
    }

    private static Map<CancellationReason.Kind, CancellationReason> reasons(String source) {
        return Map.of(
                CancellationReason.Kind.CANCELLED_BY_CALLER, CancellationReason.cancelledByCaller(source),
                CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE, CancellationReason.cancelledByParentScope(source),
                CancellationReason.Kind.CANCELLED_BY_MEMBER, CancellationReason.cancelledByMember(source),
                CancellationReason.Kind.DEADLINE_EXCEEDED, CancellationReason.deadlineExceeded(source),
                CancellationReason.Kind.ABORTED_BY_FAIL_FAST, CancellationReason.abortedByFailFast(source),
                CancellationReason.Kind.QUORUM_REACHED, CancellationReason.quorumReached(source));
    }

    @ParameterizedTest
    @ValueSource(strings = {"task", "different-source", ""})
    void payloadAndSourceNeverSelectTheBranch(String source) throws Exception {
        CancellationException shared = new CancellationException();
        for (Object value : Arrays.asList(null, new Object(), shared)) {
            exercise(ImmediateResult.succeeded(value), TaskTermination.Kind.SUCCESS, value, null);
        }
        for (boolean rejection : List.of(true, false)) {
            FailureCause cause =
                    rejection ? FailureCause.submissionRejected(shared) : FailureCause.userCodeFailure(shared);
            assertEquals(rejection, cause.submissionRejected());
            assertEquals(!rejection, cause.userCodeFailure());
            assertEquals(
                    rejection ? FailureCause.Kind.SUBMISSION_REJECTED : FailureCause.Kind.USER_CODE_FAILURE,
                    cause.kind());
            assertSame(shared, cause.cause());
            exercise(ImmediateResult.failed(cause), TaskTermination.Kind.FAILED, cause, shared);
        }
        Map<CancellationReason.Kind, CancellationReason> inputs = reasons(source);
        assertEquals(Set.of(CancellationReason.Kind.values()), inputs.keySet());
        for (Map.Entry<CancellationReason.Kind, CancellationReason> entry : inputs.entrySet()) {
            CancellationReason reason = entry.getValue();
            assertEquals(entry.getKey(), reason.kind());
            assertEquals(source, reason.source());
            exercise(ImmediateResult.cancelled(reason, shared), TaskTermination.Kind.CANCELLED, reason, shared);
        }
    }

    private static void exercise(
            ImmediateResult<Object> result,
            TaskTermination.Kind kind,
            @Nullable Object payload,
            @Nullable Throwable failure)
            throws Exception {
        TaskTermination<Object> termination = result.termination();
        String input = kind + " payload=" + payload;
        boolean success = kind == TaskTermination.Kind.SUCCESS;
        assertEquals(kind, termination.kind(), input);
        assertEquals(success, result.successful(), input);
        assertEquals(success, termination.successful(), input);
        assertSame(success ? payload : null, termination.value(), input);
        assertSame(kind == TaskTermination.Kind.FAILED ? payload : null, termination.failureCause(), input);
        assertSame(kind == TaskTermination.Kind.CANCELLED ? payload : null, termination.cancellationReason(), input);
        assertSame(termination.failureCause(), result.failureCause(), input);
        assertSame(termination.cancellationReason(), result.cancellationReason(), input);
        assertSame(failure, result.throwable(), input);
        ListenableFuture<Object> adapted = result.asFuture();
        for (boolean interrupt : List.of(false, true)) {
            try {
                if (interrupt) Thread.currentThread().interrupt();
                for (long timeout : new long[] {Long.MIN_VALUE, 0, Long.MAX_VALUE}) {
                    assertTrue(adapted.isDone(), input);
                    assertFalse(adapted.cancel(interrupt), input);
                    assertFalse(adapted.isCancelled(), input);
                    if (success) {
                        assertSame(payload, result.valueOrThrow(), input);
                        assertSame(payload, adapted.get(), input);
                        assertSame(payload, adapted.get(timeout, TimeUnit.DAYS), input);
                    } else {
                        assertSame(
                                failure,
                                assertThrows(ExecutionException.class, result::valueOrThrow, input)
                                        .getCause(),
                                input);
                        assertSame(
                                failure,
                                assertThrows(ExecutionException.class, adapted::get, input)
                                        .getCause(),
                                input);
                        assertSame(
                                failure,
                                assertThrows(ExecutionException.class, () -> adapted.get(timeout, TimeUnit.DAYS), input)
                                        .getCause(),
                                input);
                    }
                    assertEquals(interrupt, Thread.currentThread().isInterrupted(), input);
                }

                for (boolean frozen : List.of(true, false)) {
                    for (String action : List.of("return", "null", "throw")) {
                        String step = input + " viaResult=" + frozen + " action=" + action;
                        List<TaskTermination.Kind> calls = new ArrayList<>();
                        List<Object> args = new ArrayList<>();
                        RuntimeException sentinel = new IllegalStateException();
                        Object returned = action.equals("null") ? null : new Object();
                        Function<TaskTermination.Kind, Function<Object, Object>> handler = branch -> argument -> {
                            calls.add(branch);
                            args.add(argument);
                            if (action.equals("throw")) throw sentinel;
                            return returned;
                        };
                        Function<Object, Object> onValue = handler.apply(TaskTermination.Kind.SUCCESS);
                        Function<Object, Object> onFailure = handler.apply(TaskTermination.Kind.FAILED);
                        Function<Object, Object> onCancel = handler.apply(TaskTermination.Kind.CANCELLED);
                        Supplier<Object> fold = () -> frozen
                                ? result.fold(onValue, onFailure, onCancel)
                                : termination.fold(onValue, onFailure, onCancel);
                        if (action.equals("throw"))
                            assertSame(sentinel, assertThrows(IllegalStateException.class, fold::get, step), step);
                        else assertSame(returned, fold.get(), step);
                        assertEquals(List.of(kind), calls, step);
                        assertSame(payload, args.get(0), step);
                        assertEquals(interrupt, Thread.currentThread().isInterrupted(), step);
                    }
                }
            } finally {
                Thread.interrupted();
            }
        }
    }

    @Test
    @SuppressWarnings("NullAway") // Deliberately invalid factory and handler arguments.
    void nullChecksRunBeforeAnyHandlerEvenForAnUnselectedBranch() {
        CancellationReason reason = CancellationReason.cancelledByCaller();
        Exception failure = new Exception();
        assertThrows(NullPointerException.class, () -> TaskTermination.failed(null));
        assertThrows(NullPointerException.class, () -> TaskTermination.cancelled(null));
        assertThrows(NullPointerException.class, () -> FailureCause.submissionRejected(null));
        assertThrows(NullPointerException.class, () -> FailureCause.userCodeFailure(null));
        assertThrows(NullPointerException.class, () -> ImmediateResult.failed(null));
        assertThrows(NullPointerException.class, () -> ImmediateResult.cancelled(null, failure));
        assertThrows(NullPointerException.class, () -> ImmediateResult.cancelled(reason, null));
        for (ImmediateResult<Object> result : List.of(
                ImmediateResult.succeeded(null),
                ImmediateResult.failed(FailureCause.userCodeFailure(failure)),
                ImmediateResult.cancelled(reason, failure))) {
            AtomicInteger calls = new AtomicInteger();
            Function<Object, Integer> handler = ignored -> calls.incrementAndGet();
            for (int missing = 0; missing < 3; missing++) {
                Function<Object, Integer> success = missing == 0 ? null : handler;
                Function<Object, Integer> failed = missing == 1 ? null : handler;
                Function<Object, Integer> cancelled = missing == 2 ? null : handler;
                String input = result.termination().kind() + " missing=" + missing;
                assertThrows(NullPointerException.class, () -> result.fold(success, failed, cancelled), input);
                assertThrows(
                        NullPointerException.class, () -> result.termination().fold(success, failed, cancelled), input);
                assertEquals(0, calls.get(), input);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void thePolicyStopsOnlyUnsettledSlotsAndPrimaryFailureFollowsDeclarationOrder(JoinPolicy policy) throws Exception {
        try (GroupSettlementFixture fixture = new GroupSettlementFixture()) {
            for (List<Integer> order : com.google.common.collect.Collections2.permutations(List.of(0, 1, 2))) {
                for (boolean combine : new boolean[] {false, true}) {
                    for (GroupSettlementFixture.Event a : GroupSettlementFixture.Event.values()) {
                        for (GroupSettlementFixture.Event b : GroupSettlementFixture.Event.values()) {
                            for (GroupSettlementFixture.Event c : GroupSettlementFixture.Event.values()) {
                                checkSchedule(fixture, policy, order, combine, List.of(a, b, c));
                            }
                        }
                    }
                }
            }
        }
    }

    private static void checkSchedule(
            GroupSettlementFixture fixture,
            JoinPolicy policy,
            List<Integer> order,
            boolean combine,
            List<GroupSettlementFixture.Event> script)
            throws Exception {
        String input = policy + " order=" + order + " combine=" + combine + " declarations=" + script;
        List<SettableFuture<Object>> sources =
                List.of(SettableFuture.create(), SettableFuture.create(), SettableFuture.create());
        List<Exception> failures = List.of(new IOException("a"), new IllegalStateException("b"), new Exception("c"));
        GroupDraft.Step draft = fixture.runtime
                .groupDraft("schedule", GroupSettlementFixture.LIMIT)
                .joinPolicy(policy)
                .adopt(GroupSettlementFixture.KEYS.get(0), sources.get(0))
                .adopt(GroupSettlementFixture.KEYS.get(1), sources.get(1))
                .adopt(GroupSettlementFixture.KEYS.get(2), sources.get(2));
        AtomicInteger calls = new AtomicInteger();
        try (TaskGroup<?> group = combine
                ? draft.combine(GroupSettlementFixture.END, fixture.par, values -> {
                            calls.incrementAndGet();
                            return null;
                        })
                        .submitAll()
                : draft.submitAll()) {
            ListenableFuture<GroupValues> values = group.valuesFuture();
            assertFalse(values.cancel(true), input);
            List<Boolean> publication = new ArrayList<>();
            group.convergenceFuture()
                    .addListener(() -> publication.add(values.isDone()), MoreExecutors.directExecutor());
            boolean[] settled = new boolean[3];
            CancellationReason.Kind cascade = null;
            for (int index : order) {
                assertFalse(values.isDone(), input);
                assertFalse(group.convergenceFuture().isDone(), input);
                if (combine) {
                    assertFalse(group.terminalFuture().orElseThrow().isDone(), input);
                }
                for (int i = 0; i < sources.size(); i++) {
                    assertEquals(settled[i], sources.get(i).isDone(), input);
                    assertEquals(settled[i], group.futureAt(i).isDone(), input);
                }
                SettableFuture<Object> source = sources.get(index);
                GroupSettlementFixture.Event event = script.get(index);
                if (event == GroupSettlementFixture.Event.SUCCESS) {
                    assertTrue(source.set(GroupSettlementFixture.KEYS.get(index)), input);
                } else if (event == GroupSettlementFixture.Event.CANCEL) {
                    assertTrue(source.cancel(false), input);
                } else {
                    assertTrue(source.setException(failures.get(index)), input);
                }
                settled[index] = true;
                if (policy == JoinPolicy.FAIL_FAST && event != GroupSettlementFixture.Event.SUCCESS) {
                    cascade = event == GroupSettlementFixture.Event.CANCEL
                            ? CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE
                            : CancellationReason.Kind.ABORTED_BY_FAIL_FAST;
                    break;
                }
            }
            TaskGroupReport report = group.convergenceFuture().get(2, TimeUnit.SECONDS);
            assertEquals(List.of(true), publication, input);
            TaskGroupResult<?> result = group.finish();
            assertEquals(report.groupId(), result.groupId(), input);
            Set<TaskId.Unit> ids = new HashSet<>();
            Map<TaskTermination.Kind, Integer> counts = new EnumMap<>(TaskTermination.Kind.class);
            int failure = -1;
            int cancelled = -1;
            for (int index = 0; index < sources.size(); index++) {
                TaskKey<Object> key = GroupSettlementFixture.KEYS.get(index);
                ImmediateResult<?> slot = result.resultOf(key);
                assertSame(slot, result.resultOf(key.name()), input);
                assertSame(slot, result.resultAt(index), input);
                assertThrows(IllegalArgumentException.class, () -> result.resultOf(TaskKey.named(key.name())), input);
                TaskTermination.Kind kind;
                if (!settled[index] || script.get(index) == GroupSettlementFixture.Event.CANCEL) {
                    if (settled[index] && cancelled < 0) {
                        cancelled = index;
                    }
                    kind = TaskTermination.Kind.CANCELLED;
                    assertTrue(sources.get(index).isCancelled(), input);
                    assertEquals(
                            settled[index] ? CancellationReason.Kind.CANCELLED_BY_CALLER : cascade,
                            verifyNotNull(slot.cancellationReason()).kind(),
                            input);
                    assertEquals(
                            key.name(), verifyNotNull(slot.cancellationReason()).source(), input);
                } else if (script.get(index) == GroupSettlementFixture.Event.FAILURE) {
                    if (failure < 0) {
                        failure = index;
                    }
                    kind = TaskTermination.Kind.FAILED;
                    assertEquals(
                            FailureCause.Kind.USER_CODE_FAILURE,
                            verifyNotNull(slot.failureCause()).kind(),
                            input);
                    assertSame(failures.get(index), slot.throwable(), input);
                } else {
                    kind = TaskTermination.Kind.SUCCESS;
                    assertSame(key, slot.valueOrThrow(), input);
                }
                assertEquals(kind, slot.termination().kind(), input);
                counts.merge(kind, 1, Integer::sum);
                checkObservation(verifyNotNull(result.members().get(key.name())), key, slot, ids, input);
            }
            boolean success = failure < 0 && cancelled < 0;
            assertEquals(success && combine ? 1 : 0, calls.get(), input);
            if (combine) {
                assertSame(result.terminalResult(), result.resultOf(GroupSettlementFixture.END), input);
                TaskTermination.Kind terminalKind =
                        success ? TaskTermination.Kind.SUCCESS : TaskTermination.Kind.CANCELLED;
                counts.merge(terminalKind, 1, Integer::sum);
                assertEquals(
                        terminalKind,
                        result.resultOf(GroupSettlementFixture.END)
                                .termination()
                                .kind(),
                        input);
                if (success) {
                    assertNull(result.terminalValueOrThrow(), input);
                } else {
                    assertEquals(
                            cascade == null ? CancellationReason.Kind.ABORTED_BY_FAIL_FAST : cascade,
                            verifyNotNull(result.resultOf(GroupSettlementFixture.END)
                                            .cancellationReason())
                                    .kind(),
                            input);
                }
                checkObservation(
                        verifyNotNull(result.terminal()),
                        GroupSettlementFixture.END,
                        result.resultOf(GroupSettlementFixture.END),
                        ids,
                        input);
            } else {
                assertNull(result.terminalResult(), input);
                assertThrows(IllegalStateException.class, result::terminalValueOrThrow, input);
                assertThrows(IllegalArgumentException.class, () -> result.resultOf(GroupSettlementFixture.END), input);
            }
            assertEquals(counts, result.terminationKindCounts(), input);
            if (failure >= 0) {
                Throwable first = failures.get(failure);
                assertSame(first, result.termination().failure(), input);
                assertEquals(GroupSettlementFixture.KEYS.get(failure).name(), result.failedTaskName(), input);
                assertSame(result.resultAt(failure), result.failedTaskResult().orElseThrow(), input);
                assertSame(first, result.valuesResult().throwable(), input);
                assertSame(
                        first,
                        assertThrows(ExecutionException.class, () -> values.get(2, TimeUnit.SECONDS), input)
                                .getCause(),
                        input);
            } else if (cancelled >= 0) {
                assertTrue(values.isCancelled(), input);
                assertTrue(result.failedTaskResult().isEmpty(), input);
                CancellationReason reason = verifyNotNull(result.termination().cancellationReason());
                assertEquals(CancellationReason.Kind.CANCELLED_BY_MEMBER, reason.kind(), input);
                assertEquals(GroupSettlementFixture.KEYS.get(cancelled).name(), reason.source(), input);
                assertEquals(
                        reason.kind(),
                        verifyNotNull(result.valuesResult().cancellationReason())
                                .kind(),
                        input);
                assertThrows(CancellationException.class, result::valuesOrThrow, input);
                assertThrows(CancellationException.class, result::orThrow, input);
                if (combine) {
                    assertThrows(CancellationException.class, result::terminalValueOrThrow, input);
                }
            } else {
                assertSame(result, result.orThrow(), input);
                assertSame(values.get(2, TimeUnit.SECONDS), result.valuesOrThrow(), input);
            }
        }
    }

    private static void checkObservation(
            TaskExitObservation<?> observation,
            TaskKey<?> key,
            ImmediateResult<?> slot,
            Set<TaskId.Unit> ids,
            String input) {
        assertNotNull(observation, input);
        assertEquals(key.name(), observation.taskName(), input);
        assertEquals(0, observation.taskIndex(), input);
        assertNull(observation.groupId(), input);
        assertNotNull(observation.unitId(), input);
        assertTrue(ids.add(observation.unitId()), input);
        assertEquals(slot.termination().kind(), observation.termination().kind(), input);
        if (slot.successful()) {
            assertSame(slot.termination().value(), observation.result(), input);
        } else if (slot.failureCause() != null) {
            assertSame(slot.throwable(), observation.failure(), input);
        } else {
            assertEquals(
                    verifyNotNull(slot.cancellationReason()).kind(),
                    verifyNotNull(observation.termination().cancellationReason())
                            .kind(),
                    input);
            assertEquals(
                    key.name(),
                    verifyNotNull(observation.termination().cancellationReason())
                            .source(),
                    input);
        }
    }
}
