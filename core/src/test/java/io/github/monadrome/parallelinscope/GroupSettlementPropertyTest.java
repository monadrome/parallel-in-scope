package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.junit.jupiter.api.Assertions.*;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Separates declaration order, settlement order, and the join policy's stopping point. */
class GroupSettlementPropertyTest {
    private static final Duration LIMIT = Duration.ofSeconds(10);
    private static final ParId DIRECT = ParId.of("inline");
    private static final List<TaskKey<Object>> KEYS =
            List.of(TaskKey.named("a"), TaskKey.named("b"), TaskKey.named("c"));
    private static final TaskKey<Object> END = TaskKey.named("end");
    private final ExecutorService inline = MoreExecutors.newDirectExecutorService();
    private final ParRuntime runtime =
            ParRuntime.builder().register(DIRECT, inline).build();
    private final Par par = runtime.par(DIRECT);

    @AfterEach
    void shutDown() {
        runtime.close();
        inline.shutdownNow();
    }

    private enum Event {
        SUCCESS,
        FAILURE,
        CANCEL
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void thePolicyStopsOnlyUnsettledSlotsAndPrimaryFailureFollowsDeclarationOrder(JoinPolicy policy) throws Exception {
        for (List<Integer> order : com.google.common.collect.Collections2.permutations(List.of(0, 1, 2))) {
            for (boolean combine : new boolean[] {false, true}) {
                for (Event a : Event.values()) {
                    for (Event b : Event.values()) {
                        for (Event c : Event.values()) {
                            checkSchedule(policy, order, combine, List.of(a, b, c));
                        }
                    }
                }
            }
        }
    }

    private void checkSchedule(JoinPolicy policy, List<Integer> order, boolean combine, List<Event> script)
            throws Exception {
        String input = policy + " order=" + order + " combine=" + combine + " declarations=" + script;
        List<SettableFuture<Object>> sources =
                List.of(SettableFuture.create(), SettableFuture.create(), SettableFuture.create());
        List<Exception> failures = List.of(new IOException("a"), new IllegalStateException("b"), new Exception("c"));
        GroupDraft.Step draft = runtime.groupDraft("schedule", LIMIT)
                .joinPolicy(policy)
                .adopt(KEYS.get(0), sources.get(0))
                .adopt(KEYS.get(1), sources.get(1))
                .adopt(KEYS.get(2), sources.get(2));
        AtomicInteger calls = new AtomicInteger();
        try (TaskGroup<?> group = combine
                ? draft.combine(END, par, values -> {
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
                Event event = script.get(index);
                if (event == Event.SUCCESS) {
                    assertTrue(source.set(KEYS.get(index)), input);
                } else if (event == Event.CANCEL) {
                    assertTrue(source.cancel(false), input);
                } else {
                    assertTrue(source.setException(failures.get(index)), input);
                }
                settled[index] = true;
                if (policy == JoinPolicy.FAIL_FAST && event != Event.SUCCESS) {
                    cascade = event == Event.CANCEL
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
                TaskKey<Object> key = KEYS.get(index);
                ImmediateResult<?> slot = result.resultOf(key);
                assertSame(slot, result.resultOf(key.name()), input);
                assertSame(slot, result.resultAt(index), input);
                assertThrows(IllegalArgumentException.class, () -> result.resultOf(TaskKey.named(key.name())), input);
                TaskTermination.Kind kind;
                if (!settled[index] || script.get(index) == Event.CANCEL) {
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
                } else if (script.get(index) == Event.FAILURE) {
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
                assertSame(result.terminalResult(), result.resultOf(END), input);
                TaskTermination.Kind terminalKind =
                        success ? TaskTermination.Kind.SUCCESS : TaskTermination.Kind.CANCELLED;
                counts.merge(terminalKind, 1, Integer::sum);
                assertEquals(terminalKind, result.resultOf(END).termination().kind(), input);
                if (success) {
                    assertNull(result.terminalValueOrThrow(), input);
                } else {
                    assertEquals(
                            cascade == null ? CancellationReason.Kind.ABORTED_BY_FAIL_FAST : cascade,
                            verifyNotNull(result.resultOf(END).cancellationReason())
                                    .kind(),
                            input);
                }
                checkObservation(verifyNotNull(result.terminal()), END, result.resultOf(END), ids, input);
            } else {
                assertNull(result.terminalResult(), input);
                assertThrows(IllegalStateException.class, result::terminalValueOrThrow, input);
                assertThrows(IllegalArgumentException.class, () -> result.resultOf(END), input);
            }
            assertEquals(counts, result.terminationKindCounts(), input);
            if (failure >= 0) {
                Throwable first = failures.get(failure);
                assertSame(first, result.termination().failure(), input);
                assertEquals(KEYS.get(failure).name(), result.failedTaskName(), input);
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
                assertEquals(KEYS.get(cancelled).name(), reason.source(), input);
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

    enum Role {
        MEMBER,
        ADOPTED,
        TERMINAL
    }

    @ParameterizedTest
    @EnumSource(Role.class)
    void aBusinessThrowableKeepsItsIdentityAndDeterminesEveryAggregateRead(Role role) {
        for (Throwable failure : List.of(
                new IOException("checked"),
                new InterruptedException("business"),
                new TimeoutException("business"),
                new CancellationException("business"),
                new IllegalStateException("unchecked"),
                new AssertionError("error"))) {
            String input = role + " " + failure.getClass().getName();
            TaskKey<Object> first = KEYS.get(0);
            SettableFuture<Object> source = SettableFuture.create();
            GroupStep draft;
            if (role == Role.ADOPTED) {
                assertTrue(source.setException(failure));
                draft = runtime.group("failure", LIMIT).adopt(first, source);
            } else {
                draft = runtime.group("failure", LIMIT).par(first, par, () -> {
                    if (role == Role.MEMBER) {
                        throwBusiness(failure);
                    }
                    return first;
                });
            }
            TaskGroupResult<Object> result = draft.combineValues(END, par, values -> {
                        throwBusiness(failure);
                        return null;
                    })
                    .runAll();
            ImmediateResult<Object> slot = result.resultOf(role == Role.TERMINAL ? END : first);
            assertEquals(
                    FailureCause.Kind.USER_CODE_FAILURE,
                    verifyNotNull(slot.failureCause()).kind(),
                    input);
            assertSame(failure, slot.throwable(), input);
            assertSame(
                    failure,
                    assertThrows(ExecutionException.class, slot::valueOrThrow, input)
                            .getCause(),
                    input);
            assertSame(slot, result.failedTaskResult().orElseThrow(), input);
            for (Executable read :
                    List.<Executable>of(result::terminalValueOrThrow, result::orThrow, result::valuesOrThrow)) {
                if (failure instanceof RuntimeException || failure instanceof Error) {
                    assertSame(failure, assertThrows(failure.getClass(), read, input), input);
                } else {
                    assertSame(
                            failure,
                            assertThrows(CompletionException.class, read, input).getCause(),
                            input);
                }
            }
        }
    }

    private static void throwBusiness(Throwable failure) throws Exception {
        if (failure instanceof Error) {
            throw (Error) failure;
        }
        throw (Exception) failure;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failingValueListenersAndLateObserversSeeTheSameCommittedOutcome(boolean early) throws Exception {
        for (Event event : Event.values()) {
            SettableFuture<Object> source = SettableFuture.create();
            RuntimeException business = new IllegalArgumentException("business");
            AtomicInteger callbacks = new AtomicInteger();
            try (TaskGroup<Void> group = runtime.groupDraft("views", LIMIT)
                    .adopt(KEYS.get(0), source)
                    .submitAll()) {
                if (early) {
                    group.valuesFuture()
                            .addListener(
                                    () -> {
                                        callbacks.incrementAndGet();
                                        throw new AssertionError("listener");
                                    },
                                    MoreExecutors.directExecutor());
                }
                switch (event) {
                    case CANCEL:
                        assertTrue(source.cancel(false));
                        break;
                    case FAILURE:
                        assertTrue(source.setException(business));
                        break;
                    case SUCCESS:
                        assertTrue(source.set(KEYS));
                        break;
                }
                TaskGroupReport report = group.convergenceFuture().get(2, TimeUnit.SECONDS);
                TaskExitObservation<TaskGroupReport> summary =
                        group.convergenceFuture().completionFuture().get(2, TimeUnit.SECONDS);
                assertEquals(early ? 1 : 0, callbacks.get(), event.name());
                assertSame(report, summary.result());
                assertEquals(report.startTimeNanos(), summary.startTimeNanos());
                assertEquals(report.endTimeNanos(), summary.endTimeNanos());
                assertEquals(report.groupId(), summary.groupId());
                ListenableFuture<GroupValues> values = group.valuesFuture();
                if (event == Event.SUCCESS) {
                    assertTrue(report.termination().successful());
                    assertSame(KEYS, values.get(2, TimeUnit.SECONDS).valueAt(0));
                } else if (event == Event.CANCEL) {
                    assertTrue(values.isCancelled());
                    assertEquals(
                            CancellationReason.Kind.CANCELLED_BY_MEMBER,
                            verifyNotNull(report.termination().cancellationReason())
                                    .kind());
                } else {
                    assertSame(business, report.termination().failure());
                    assertSame(
                            business,
                            assertThrows(ExecutionException.class, () -> values.get(2, TimeUnit.SECONDS))
                                    .getCause());
                }
            }
        }
    }
}
