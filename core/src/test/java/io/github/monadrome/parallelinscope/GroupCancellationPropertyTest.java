package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.junit.jupiter.api.Assertions.*;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationToken.State;
import io.github.monadrome.parallelinscope.TaskAttributionCases.Event;
import io.github.monadrome.parallelinscope.TaskAttributionCases.Outcome;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Properties of {@code design/task-group-cancellation.md}. */
class GroupCancellationPropertyTest {
    private static final ScopeLocal<String> TRACE = ScopeLocal.named("trace");

    @ParameterizedTest
    @ValueSource(ints = {80, 100, 150})
    void admissionFixesTheParentInputsAndAllTimersBeforeAnyHandoff(int outer) throws Exception {
        try (GroupScheduleFixture fixture = new GroupScheduleFixture()) {
            for (int member : new int[] {0, 40, 80, 100, -1}) {
                for (int terminal : new int[] {0, 40, 80, 100, -1}) {
                    String input = "outer=" + outer + " member=" + member + " terminal=" + terminal;
                    SettableFuture<String> source = SettableFuture.create();
                    List<TaskExecutionContext> executions = new ArrayList<>();
                    GroupDraft.Combined<String> draft = fixture.runtime
                            .groupDraft("inner", GroupScheduleFixture.LIMIT)
                            .binding(TRACE, "group")
                            .par(
                                    GroupScheduleFixture.FIRST,
                                    fixture.queued,
                                    GroupScheduleFixture.budget(member).binding(GroupScheduleFixture.USER, "first"),
                                    () -> read(executions))
                            .adopt(GroupScheduleFixture.SOURCE, source)
                            .par(
                                    GroupScheduleFixture.SECOND,
                                    fixture.queued,
                                    TaskOptions.inheritTimeout().inheritExcept(TRACE),
                                    () -> read(executions))
                            .combine(
                                    GroupScheduleFixture.END,
                                    fixture.direct,
                                    GroupScheduleFixture.budget(terminal).binding(TRACE, "terminal"),
                                    values -> read(executions));
                    assertEquals(0, fixture.clock.pendingHandles(), input);
                    assertTrue(fixture.handoffs.isEmpty(), input);
                    assertTrue(fixture.timers.isEmpty(), input);
                    fixture.clock.advanceWithoutFiring(Duration.ofNanos(7));
                    long now = fixture.clock.read();
                    long groupDue = now + Math.min(outer, 100);
                    long memberDue = member <= 0 ? groupDue : Math.min(now + member, groupDue);
                    long terminalDue = terminal <= 0 ? groupDue : Math.min(now + terminal, groupDue);
                    TaskFuture<String> parent = fixture.direct.submit(
                            "parent",
                            () -> {
                                TaskExecutionContext caller = verifyNotNull(TaskExecutionContext.current());
                                try (TaskGroup<String> group = draft.submitAll()) {
                                    List<Long> expected = new ArrayList<>(List.of(now + outer));
                                    if (groupDue < now + outer) {
                                        expected.add(groupDue);
                                    }
                                    if (memberDue < groupDue) {
                                        expected.add(memberDue);
                                    }
                                    if (terminalDue < groupDue) {
                                        expected.add(terminalDue);
                                    }
                                    List<Long> registered = new ArrayList<>(fixture.timersAtHandoff.get(1));
                                    Collections.sort(expected);
                                    Collections.sort(registered);
                                    assertEquals(expected, registered, input);
                                    assertEquals(expected.size(), fixture.clock.pendingHandles(), input);
                                    assertEquals(2, fixture.commands.size(), input);
                                    fixture.clock.advanceWithoutFiring(Duration.ofNanos(3));
                                    List<Runnable> releases = new ArrayList<>(fixture.commands);
                                    releases.add(() -> assertTrue(source.set("external")));
                                    Collections.rotate(releases, Math.floorMod(member + terminal, 3));
                                    releases.forEach(Runnable::run);
                                    assertTrue(group.convergenceFuture().isDone(), input);
                                    TaskGroupResult<String> result =
                                            group.finish().orThrow();
                                    assertEquals(groupDue, result.deadlineNanos(), input);
                                    assertEquals(
                                            "first/group",
                                            result.valuesOrThrow().valueOf(GroupScheduleFixture.FIRST),
                                            input);
                                    assertEquals(
                                            "parent/-",
                                            result.valuesOrThrow().valueOf(GroupScheduleFixture.SECOND),
                                            input);
                                    assertEquals("parent/terminal", result.terminalValueOrThrow(), input);
                                    assertEquals(3, executions.size(), input);
                                    for (TaskExecutionContext task : executions) {
                                        MultiTaskContext unit = task.multiTaskContext();
                                        assertSame(caller.multiTaskContext(), unit.structuralParent(), input);
                                        assertEquals(result.startTimeNanos(), task.submitTimeNanos(), input);
                                        long due = unit.name().equals(GroupScheduleFixture.FIRST.name())
                                                ? memberDue
                                                : unit.name().equals(GroupScheduleFixture.END.name())
                                                        ? terminalDue
                                                        : groupDue;
                                        assertEquals(due, unit.deadlineNanos(), input);
                                    }
                                    assertSame(caller, verifyNotNull(TaskExecutionContext.current()), input);
                                    assertTrue(TRACE.find().isEmpty(), input);
                                    return GroupScheduleFixture.USER.get();
                                }
                            },
                            GroupScheduleFixture.budget(outer).binding(GroupScheduleFixture.USER, "parent"));
                    assertEquals("parent", parent.get(2, TimeUnit.SECONDS), input);
                    assertEquals(0, fixture.clock.pendingHandles(), input);
                    assertEquals(
                            List.of(
                                    GroupScheduleFixture.DIRECT,
                                    GroupScheduleFixture.QUEUE,
                                    GroupScheduleFixture.QUEUE,
                                    GroupScheduleFixture.DIRECT),
                            fixture.handoffs,
                            input);
                    fixture.timers.clear();
                    fixture.timersAtHandoff.clear();
                    fixture.commands.clear();
                    fixture.handoffs.clear();
                }
            }
        }
    }

    private static String read(List<TaskExecutionContext> executions) {
        executions.add(verifyNotNull(TaskExecutionContext.current()));
        return GroupScheduleFixture.USER.find().orElse("-") + "/" + TRACE.find().orElse("-");
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void eitherTighterDeadlineCancelsTheGroupBeforeAWaitingCommandCanRun(JoinPolicy policy) throws Exception {
        try (GroupScheduleFixture fixture = new GroupScheduleFixture()) {
            for (boolean terminal : new boolean[] {false, true}) {
                SettableFuture<String> pending = SettableFuture.create();
                AtomicInteger entered = new AtomicInteger();
                TaskOptions memberBudget = GroupScheduleFixture.budget(terminal ? 0 : 20);
                TaskOptions terminalBudget = GroupScheduleFixture.budget(terminal ? 20 : 0);
                try (TaskGroup<String> group = fixture.runtime
                        .groupDraft("cancel", GroupScheduleFixture.LIMIT)
                        .joinPolicy(policy)
                        .par(GroupScheduleFixture.FIRST, fixture.direct, () -> "done")
                        .par(
                                GroupScheduleFixture.SECOND,
                                fixture.queued,
                                memberBudget,
                                () -> "late" + entered.incrementAndGet())
                        .adopt(GroupScheduleFixture.SOURCE, pending)
                        .combine(
                                GroupScheduleFixture.END,
                                fixture.queued,
                                terminalBudget,
                                values -> "terminal" + entered.incrementAndGet())
                        .submitAll()) {
                    assertEquals(2, fixture.clock.pendingHandles());
                    fixture.clock.advance(Duration.ofNanos(19));
                    assertFalse(group.convergenceFuture().isDone());
                    assertFalse(pending.isDone());
                    fixture.clock.advance(Duration.ofNanos(1));
                    assertTrue(group.convergenceFuture().isDone());
                    assertTrue(pending.isCancelled());
                    assertEquals(1, fixture.commands.size());
                    fixture.commands.remove(0).run();
                    assertEquals(0, entered.get());
                    TaskGroupResult<String> result = group.finish();
                    assertEquals(
                            "done", result.resultOf(GroupScheduleFixture.FIRST).valueOrThrow());
                    assertEquals(
                            CancellationReason.Kind.DEADLINE_EXCEEDED,
                            verifyNotNull(result.termination().cancellationReason())
                                    .kind());
                    for (TaskKey<String> key : List.of(
                            GroupScheduleFixture.SECOND, GroupScheduleFixture.SOURCE, GroupScheduleFixture.END)) {
                        assertEquals(
                                CancellationReason.Kind.DEADLINE_EXCEEDED,
                                verifyNotNull(result.resultOf(key).cancellationReason())
                                        .kind(),
                                key.name());
                    }
                    assertEquals(0, fixture.clock.pendingHandles());
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void selfWaitIsRejectedBeforeCancellationInBothMemberAndTerminal(boolean terminal) throws Exception {
        try (GroupScheduleFixture fixture = new GroupScheduleFixture()) {
            for (boolean nested : new boolean[] {true, false}) {
                AtomicReference<TaskGroup<String>> current = new AtomicReference<>();
                SettableFuture<String> sibling = SettableFuture.create();
                Callable<String> check = () -> {
                    TaskGroup<String> active = verifyNotNull(current.get());
                    assertThrows(IllegalStateException.class, active::close);
                    assertThrows(IllegalStateException.class, () -> active.awaitExecutionExit(Duration.ZERO));
                    Checkpoints.checkpoint();
                    return "guarded";
                };
                Callable<String> task = nested
                        ? () -> fixture.direct
                                .submit("nested", check, TaskOptions.inheritTimeout())
                                .get(2, TimeUnit.SECONDS)
                        : check;
                try (TaskGroup<String> group = fixture.runtime
                        .groupDraft("guard", GroupScheduleFixture.LIMIT)
                        .closeGrace(Duration.ZERO)
                        .par(
                                GroupScheduleFixture.FIRST,
                                terminal ? fixture.direct : fixture.queued,
                                terminal ? () -> "first" : task)
                        .adopt(GroupScheduleFixture.SOURCE, sibling)
                        .combine(
                                GroupScheduleFixture.END,
                                terminal ? fixture.queued : fixture.direct,
                                values -> terminal ? task.call() : values.valueOf(GroupScheduleFixture.FIRST))
                        .submitAll()) {
                    current.set(group);
                    if (terminal) {
                        assertTrue(sibling.set("ready"));
                    }
                    assertEquals(1, fixture.commands.size());
                    fixture.commands.remove(0).run();
                    if (!terminal) {
                        assertFalse(sibling.isDone());
                        assertTrue(sibling.set("ready"));
                    }
                    assertTrue(group.convergenceFuture().isDone());
                    assertEquals("guarded", group.finish().terminalValueOrThrow());
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Event.class)
    void onlyACommittedDecisionAtSettlementCanReclassifyTheOuterFailure(Event event) throws Exception {
        for (String timing : List.of("before", "after", "expiredOnly", "ownCascade")) {
            ManualClock clock = new ManualClock();
            CancellationToken token = new CancellationToken(null, 1, clock.ticker());
            SettableFuture<Object> delegate = SettableFuture.create();
            Task<Object> task = Task.of("element", token, delegate);
            Outcome outcome = new Outcome(event);
            if (timing.equals("ownCascade")) {
                assertFalse(ScopeJoin.bind(token, List.of(task), Futures.immediateVoidFuture(), clock.scheduler())
                        .isDone());
            }
            if (timing.equals("before")) token.timeoutCancel();
            if (timing.equals("expiredOnly")) clock.advanceWithoutFiring(Duration.ofNanos(1));
            assertFalse(task.terminationFuture().isDone(), timing);
            outcome.settle(delegate);
            assertTrue(task.terminationFuture().isDone(), timing);
            if (timing.equals("ownCascade")) {
                assertEquals(
                        outcome.failure == null && event != Event.CANCEL ? State.COMPLETED : State.FAIL_FAST,
                        token.state(),
                        timing);
            }
            token.timeoutCancel();
            token.cancel();
            boolean cancellationShape =
                    event == Event.CANCEL || event == Event.INTERRUPTION || event == Event.CANCELLATION;
            CancellationReason.Kind expected = timing.equals("before") && cancellationShape
                    ? CancellationReason.Kind.DEADLINE_EXCEEDED
                    : event == Event.CANCEL ? CancellationReason.Kind.CANCELLED_BY_CALLER : null;
            outcome.check(task, expected, timing);
        }
    }
}
