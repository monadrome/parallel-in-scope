package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Each handoff and virtual deadline runs only when the test chooses to deliver it. */
class GroupSchedulePropertyTest {
    private static final Duration LIMIT = Duration.ofNanos(100);
    private static final ScopeLocal<String> USER = ScopeLocal.named("user");
    private static final ScopeLocal<String> TRACE = ScopeLocal.named("trace");
    private static final TaskKey<String> FIRST = TaskKey.named("first");
    private static final TaskKey<String> SECOND = TaskKey.named("second");
    private static final TaskKey<String> SOURCE = TaskKey.named("source");
    private static final TaskKey<String> END = TaskKey.named("end");
    private static final ParId DIRECT = ParId.of("direct");
    private static final ParId QUEUE = ParId.of("queue");
    private static final ParId REJECT = ParId.of("reject");

    private final ManualClock clock = new ManualClock();
    private final ExecutorService executor = MoreExecutors.newDirectExecutorService();
    private final List<Long> timers = new ArrayList<>();
    private final List<ParId> handoffs = new ArrayList<>();
    private final List<Runnable> commands = new ArrayList<>();
    private final List<List<Long>> timersAtHandoff = new ArrayList<>();
    private final AssertionError rejectedTimer = new AssertionError("timer registration");
    private int rejectTimerAt;
    private final ParRuntime runtime = ParRuntime.builder()
            .ticker(clock.ticker())
            .timeoutScheduler(scheduler())
            .register(DIRECT, recording(DIRECT))
            .register(QUEUE, recording(QUEUE))
            .register(REJECT, recording(REJECT))
            .build();
    private final Par direct = runtime.par(DIRECT);
    private final Par queued = runtime.par(QUEUE);
    private final Par reject = runtime.par(REJECT);

    private ExecutorService recording(ParId id) {
        return new ForwardingExecutorService() {
            @Override
            protected ExecutorService delegate() {
                return executor;
            }

            @Override
            public void execute(Runnable command) {
                handoffs.add(id);
                timersAtHandoff.add(List.copyOf(timers));
                if (id.equals(REJECT)) {
                    throw new RejectedExecutionException("scripted rejection");
                }
                if (id.equals(QUEUE)) {
                    commands.add(command);
                } else {
                    command.run();
                }
            }
        };
    }

    private ScheduledExecutorService scheduler() {
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        when(scheduler.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
                .thenAnswer(call -> {
                    if (timers.size() + 1 == rejectTimerAt) {
                        throw rejectedTimer;
                    }
                    Runnable action = call.getArgument(0);
                    long delay = call.getArgument(1);
                    TimeUnit unit = call.getArgument(2);
                    timers.add(clock.read() + unit.toNanos(delay));
                    return clock.scheduler().schedule(action, delay, unit);
                });
        return scheduler;
    }

    @AfterEach
    void shutDown() {
        runtime.close();
        executor.shutdownNow();
    }

    private static TaskOptions budget(int nanos) {
        if (nanos == 0) {
            return TaskOptions.inheritTimeout();
        }
        return TaskOptions.timeout(nanos < 0 ? Duration.ofSeconds(Long.MAX_VALUE) : Duration.ofNanos(nanos));
    }

    @ParameterizedTest
    @ValueSource(ints = {80, 100, 150})
    void admissionFixesTheParentInputsAndAllTimersBeforeAnyHandoff(int outer) throws Exception {
        for (int member : new int[] {0, 40, 80, 100, -1}) {
            for (int terminal : new int[] {0, 40, 80, 100, -1}) {
                String input = "outer=" + outer + " member=" + member + " terminal=" + terminal;
                SettableFuture<String> source = SettableFuture.create();
                List<TaskExecutionContext> executions = new ArrayList<>();
                GroupDraft.Combined<String> draft = runtime.groupDraft("inner", LIMIT)
                        .binding(TRACE, "group")
                        .par(FIRST, queued, budget(member).binding(USER, "first"), () -> read(executions))
                        .adopt(SOURCE, source)
                        .par(SECOND, queued, TaskOptions.inheritTimeout().inheritExcept(TRACE), () -> read(executions))
                        .combine(END, direct, budget(terminal).binding(TRACE, "terminal"), values -> read(executions));
                assertEquals(0, clock.pendingHandles(), input);
                assertTrue(handoffs.isEmpty(), input);
                assertTrue(timers.isEmpty(), input);
                clock.advanceWithoutFiring(Duration.ofNanos(7));
                long now = clock.read();
                long groupDue = now + Math.min(outer, 100);
                long memberDue = member <= 0 ? groupDue : Math.min(now + member, groupDue);
                long terminalDue = terminal <= 0 ? groupDue : Math.min(now + terminal, groupDue);
                TaskFuture<String> parent = direct.submit(
                        "parent",
                        () -> {
                            TaskExecutionContext caller = verifyNotNull(TaskExecutionContext.current());
                            try (TaskGroup<String> group = draft.submitAll()) {
                                List<Long> expected = new ArrayList<>(List.of(now + outer, groupDue));
                                if (memberDue < groupDue) {
                                    expected.add(memberDue);
                                }
                                if (terminalDue < groupDue) {
                                    expected.add(terminalDue);
                                }
                                List<Long> registered = new ArrayList<>(timersAtHandoff.get(1));
                                Collections.sort(expected);
                                Collections.sort(registered);
                                assertEquals(expected, registered, input);
                                assertEquals(expected.size(), clock.pendingHandles(), input);
                                assertEquals(2, commands.size(), input);
                                clock.advanceWithoutFiring(Duration.ofNanos(3));
                                List<Runnable> releases = new ArrayList<>(commands);
                                releases.add(() -> assertTrue(source.set("external")));
                                Collections.rotate(releases, Math.floorMod(member + terminal, 3));
                                releases.forEach(Runnable::run);
                                assertTrue(group.convergenceFuture().isDone(), input);
                                TaskGroupResult<String> result = group.finish().orThrow();
                                assertEquals(groupDue, result.deadlineNanos(), input);
                                assertEquals(
                                        "first/group", result.valuesOrThrow().valueOf(FIRST), input);
                                assertEquals("parent/-", result.valuesOrThrow().valueOf(SECOND), input);
                                assertEquals("parent/terminal", result.terminalValueOrThrow(), input);
                                assertEquals(3, executions.size(), input);
                                for (TaskExecutionContext task : executions) {
                                    MultiTaskContext unit = task.multiTaskContext();
                                    assertSame(caller.multiTaskContext(), unit.structuralParent(), input);
                                    assertEquals(result.startTimeNanos(), task.submitTimeNanos(), input);
                                    long due = unit.name().equals(FIRST.name())
                                            ? memberDue
                                            : unit.name().equals(END.name()) ? terminalDue : groupDue;
                                    assertEquals(due, unit.deadlineNanos(), input);
                                }
                                assertSame(caller, verifyNotNull(TaskExecutionContext.current()), input);
                                assertTrue(TRACE.find().isEmpty(), input);
                                return USER.get();
                            }
                        },
                        budget(outer).binding(USER, "parent"));
                assertEquals("parent", parent.get(2, TimeUnit.SECONDS), input);
                assertEquals(0, clock.pendingHandles(), input);
                assertEquals(List.of(DIRECT, QUEUE, QUEUE, DIRECT), handoffs, input);
                timers.clear();
                timersAtHandoff.clear();
                commands.clear();
                handoffs.clear();
            }
        }
    }

    private static String read(List<TaskExecutionContext> executions) {
        executions.add(verifyNotNull(TaskExecutionContext.current()));
        return USER.find().orElse("-") + "/" + TRACE.find().orElse("-");
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void eitherTighterDeadlineCancelsTheGroupBeforeAWaitingCommandCanRun(JoinPolicy policy) throws Exception {
        for (boolean terminal : new boolean[] {false, true}) {
            SettableFuture<String> pending = SettableFuture.create();
            AtomicInteger entered = new AtomicInteger();
            TaskOptions memberBudget = budget(terminal ? 0 : 20);
            TaskOptions terminalBudget = budget(terminal ? 20 : 0);
            try (TaskGroup<String> group = runtime.groupDraft("cancel", LIMIT)
                    .joinPolicy(policy)
                    .par(FIRST, direct, () -> "done")
                    .par(SECOND, queued, memberBudget, () -> "late" + entered.incrementAndGet())
                    .adopt(SOURCE, pending)
                    .combine(END, queued, terminalBudget, values -> "terminal" + entered.incrementAndGet())
                    .submitAll()) {
                assertEquals(2, clock.pendingHandles());
                clock.advance(Duration.ofNanos(19));
                assertFalse(group.convergenceFuture().isDone());
                assertFalse(pending.isDone());
                clock.advance(Duration.ofNanos(1));
                assertTrue(group.convergenceFuture().isDone());
                assertTrue(pending.isCancelled());
                assertEquals(1, commands.size());
                commands.remove(0).run();
                assertEquals(0, entered.get());
                TaskGroupResult<String> result = group.finish();
                assertEquals("done", result.resultOf(FIRST).valueOrThrow());
                assertEquals(
                        CancellationReason.Kind.DEADLINE_EXCEEDED,
                        verifyNotNull(result.termination().cancellationReason()).kind());
                for (TaskKey<String> key : List.of(SECOND, SOURCE, END)) {
                    assertEquals(
                            CancellationReason.Kind.DEADLINE_EXCEEDED,
                            verifyNotNull(result.resultOf(key).cancellationReason())
                                    .kind(),
                            key.name());
                }
                assertEquals(0, clock.pendingHandles());
            }
        }
    }

    enum Outcome {
        SUCCESS,
        FAILURE,
        REJECT,
        CANCEL
    }

    @ParameterizedTest
    @EnumSource(Outcome.class)
    void bothCombineNamesAndOmittedOptionsHaveTheSameGateAndDeadline(Outcome outcome) {
        for (boolean alias : new boolean[] {true, false}) {
            for (boolean explicit : new boolean[] {true, false}) {
                String scenario = outcome + " alias=" + alias + " explicit=" + explicit;
                GroupStart start = runtime.group("alias", LIMIT).binding(USER, "group");
                if (outcome == Outcome.CANCEL) {
                    start.cancelOn(Futures.immediateVoidFuture());
                }
                IllegalStateException failure = new IllegalStateException("member failed");
                GroupStep step = start.par(FIRST, direct, () -> {
                    if (outcome == Outcome.FAILURE) {
                        throw failure;
                    }
                    return null;
                });
                AtomicInteger entered = new AtomicInteger();
                Combiner<GroupValues, String> body = values -> {
                    entered.incrementAndGet();
                    assertNull(values.valueOf(FIRST));
                    assertEquals(
                            100L,
                            verifyNotNull(TaskExecutionContext.current())
                                    .multiTaskContext()
                                    .deadlineNanos());
                    return USER.get();
                };
                Par target = outcome == Outcome.REJECT ? reject : direct;
                TaskOptions options = TaskOptions.inheritTimeout();
                CombinedGroupStep<String> combined = alias
                        ? explicit
                                ? step.combineValues(END, target, options, body)
                                : step.combineValues(END, target, body)
                        : explicit ? step.combine(END, target, options, body) : step.combine(END, target, body);
                TaskGroupResult<String> result = combined.runAll();
                assertEquals(outcome == Outcome.SUCCESS ? 1 : 0, entered.get(), scenario);
                switch (outcome) {
                    case SUCCESS:
                        assertEquals("group", result.terminalValueOrThrow(), scenario);
                        assertEquals(List.of(DIRECT, DIRECT), handoffs, scenario);
                        break;
                    case FAILURE:
                        assertSame(failure, result.resultOf(FIRST).throwable(), scenario);
                        assertEquals(
                                CancellationReason.Kind.ABORTED_BY_FAIL_FAST,
                                verifyNotNull(result.resultOf(END).cancellationReason())
                                        .kind(),
                                scenario);
                        assertEquals(List.of(DIRECT), handoffs, scenario);
                        break;
                    case REJECT:
                        assertEquals(
                                FailureCause.Kind.SUBMISSION_REJECTED,
                                verifyNotNull(result.resultOf(END).failureCause())
                                        .kind(),
                                scenario);
                        assertEquals(END.name(), result.failedTaskName(), scenario);
                        assertEquals(List.of(DIRECT, REJECT), handoffs, scenario);
                        break;
                    case CANCEL:
                        assertEquals(
                                CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                                verifyNotNull(result.resultOf(END).cancellationReason())
                                        .kind(),
                                scenario);
                        assertTrue(handoffs.isEmpty(), scenario);
                        break;
                }
                handoffs.clear();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void immediateRejectionStopsOnlyTheEligibleSuffixUnderFailFast(JoinPolicy policy) throws Exception {
        for (boolean rejectFirst : new boolean[] {false, true}) {
            AtomicInteger entered = new AtomicInteger();
            Callable<String> body = () -> "call-" + entered.incrementAndGet();
            try (TaskGroup<String> group = runtime.groupDraft("order", LIMIT)
                    .joinPolicy(policy)
                    .par(FIRST, rejectFirst ? reject : queued, body)
                    .adopt(SOURCE, Futures.immediateFuture("source"))
                    .par(SECOND, rejectFirst ? queued : reject, body)
                    .par(TaskKey.named("tail"), direct, body)
                    .combine(END, direct, values -> body.call())
                    .submitAll()) {
                boolean await = policy == JoinPolicy.AWAIT_ALL;
                List<ParId> expected = rejectFirst
                        ? await ? List.of(REJECT, QUEUE, DIRECT) : List.of(REJECT)
                        : await ? List.of(QUEUE, REJECT, DIRECT) : List.of(QUEUE, REJECT);
                assertEquals(expected, handoffs);
                assertEquals(!await, group.convergenceFuture().isDone());
                commands.forEach(Runnable::run);
                assertTrue(group.convergenceFuture().isDone());
                TaskGroupResult<String> result = group.finish();
                assertEquals(4, result.results().size());
                assertEquals(await ? 2 : 0, entered.get());
                assertEquals(
                        FailureCause.Kind.SUBMISSION_REJECTED,
                        verifyNotNull(result.resultOf(rejectFirst ? FIRST : SECOND)
                                        .failureCause())
                                .kind());
                assertEquals(
                        await, result.resultOf(rejectFirst ? SECOND : FIRST).successful());
                assertEquals(await, result.resultOf("tail").successful());
                assertEquals(!rejectFirst || await, result.resultOf(SOURCE).successful());
                assertEquals(
                        CancellationReason.Kind.ABORTED_BY_FAIL_FAST,
                        verifyNotNull(result.resultOf(END).cancellationReason()).kind());
                commands.clear();
                handoffs.clear();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void selfWaitIsRejectedBeforeCancellationInBothMemberAndTerminal(boolean terminal) throws Exception {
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
                    ? () -> direct.submit("nested", check, TaskOptions.inheritTimeout())
                            .get(2, TimeUnit.SECONDS)
                    : check;
            try (TaskGroup<String> group = runtime.groupDraft("guard", LIMIT)
                    .closeGrace(Duration.ZERO)
                    .par(FIRST, terminal ? direct : queued, terminal ? () -> "first" : task)
                    .adopt(SOURCE, sibling)
                    .combine(END, terminal ? queued : direct, values -> terminal ? task.call() : values.valueOf(FIRST))
                    .submitAll()) {
                current.set(group);
                if (terminal) {
                    assertTrue(sibling.set("ready"));
                }
                assertEquals(1, commands.size());
                commands.remove(0).run();
                if (!terminal) {
                    assertFalse(sibling.isDone());
                    assertTrue(sibling.set("ready"));
                }
                assertTrue(group.convergenceFuture().isDone());
                assertEquals("guarded", group.finish().terminalValueOrThrow());
            }
        }
    }

    enum Origin {
        REQUEST,
        CHECKPOINT,
        CHILD_FAILURE
    }

    @ParameterizedTest
    @EnumSource(Origin.class)
    void filteringInputsCannotChangeTheStructuralParentOrAncestorCancellation(Origin origin) {
        TransmittableThreadLocal<String> ttl = new TransmittableThreadLocal<>();
        try {
            for (int choice = 0; choice < 3; choice++) {
                int filter = choice;
                SettableFuture<String> request = SettableFuture.create();
                SettableFuture<String> pending = SettableFuture.create();
                SettableFuture<String> trigger = SettableFuture.create();
                IllegalStateException failure = new IllegalStateException("child");
                List<TaskGroupResult<Void>> observed = new ArrayList<>();
                List<String> restored = new ArrayList<>();
                List<String> facts = new ArrayList<>();
                ttl.set("legacy");
                long due = clock.read() + LIMIT.toNanos();
                TaskGroupResult<Void> outer = runtime.group("outer", LIMIT)
                        .binding(USER, "parent")
                        .cancelOn(request)
                        .par(FIRST, direct, () -> {
                            TaskExecutionContext parent = verifyNotNull(TaskExecutionContext.current());
                            GroupDraft.Start start = runtime.groupDraftInheriting("child");
                            if (filter == 1) {
                                start.inheritExcept(USER);
                            } else if (filter == 2) {
                                start.baseContext(ScopeContext.empty());
                            }
                            try (TaskGroup<Void> child = start.par(FIRST, direct, () -> {
                                        MultiTaskContext unit = verifyNotNull(TaskExecutionContext.current())
                                                .multiTaskContext();
                                        assertSame(parent.multiTaskContext(), unit.structuralParent());
                                        assertEquals(due, unit.deadlineNanos());
                                        facts.add(USER.find().orElse("-") + "/" + ttl.get());
                                        return "ok";
                                    })
                                    .adopt(SECOND, trigger)
                                    .adopt(SOURCE, pending)
                                    .submitAll()) {
                                assertFalse(child.convergenceFuture().isDone());
                                assertEquals(2, clock.pendingHandles());
                                if (origin == Origin.CHECKPOINT) {
                                    clock.advanceWithoutFiring(LIMIT);
                                    assertThrows(
                                            java.util.concurrent.CancellationException.class, Checkpoints::checkpoint);
                                } else if (origin == Origin.REQUEST) {
                                    assertTrue(request.set("stop"));
                                } else {
                                    assertTrue(trigger.setException(failure));
                                    Checkpoints.checkpoint();
                                }
                                assertTrue(child.convergenceFuture().isDone());
                                observed.add(child.finish());
                                // Cancellation can turn an assertion in this member into a late failure.
                                restored.add(USER.get());
                                return "parent";
                            }
                        })
                        .runAll();
                String input = "origin=" + origin + " filter=" + choice;
                assertEquals(List.of((choice == 0 ? "parent" : "-") + "/legacy"), facts, input);
                assertEquals(1, observed.size(), input);
                assertEquals(List.of("parent"), restored, input);
                TaskGroupResult<Void> child = observed.get(0);
                assertTrue(pending.isCancelled(), input);
                assertEquals("ok", child.resultOf(FIRST).termination().value(), input);
                if (origin == Origin.CHILD_FAILURE) {
                    assertSame(failure, child.termination().failure(), input);
                    assertEquals("parent", outer.valuesOrThrow().valueOf(FIRST), input);
                    assertEquals(
                            CancellationReason.Kind.ABORTED_BY_FAIL_FAST,
                            verifyNotNull(child.resultOf(SOURCE).cancellationReason())
                                    .kind(),
                            input);
                } else {
                    CancellationReason.Kind reason = origin == Origin.CHECKPOINT
                            ? CancellationReason.Kind.DEADLINE_EXCEEDED
                            : CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE;
                    assertEquals(
                            reason,
                            verifyNotNull(child.termination().cancellationReason())
                                    .kind(),
                            input);
                    assertEquals(
                            reason,
                            verifyNotNull(child.resultOf(SOURCE).cancellationReason())
                                    .kind(),
                            input);
                    assertEquals(
                            reason,
                            verifyNotNull(child.resultOf(SECOND).cancellationReason())
                                    .kind(),
                            input);
                    assertEquals(
                            reason,
                            verifyNotNull(outer.resultOf(FIRST).cancellationReason())
                                    .kind(),
                            input);
                    assertEquals(
                            origin == Origin.REQUEST ? CancellationReason.Kind.CANCELLED_BY_CALLER : reason,
                            verifyNotNull(outer.termination().cancellationReason())
                                    .kind(),
                            input);
                }
                assertEquals(0, clock.pendingHandles());
            }
        } finally {
            ttl.remove();
        }
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void theChildSelectsItsOwnJoinPolicyEvenWhenTheParentAwaitsAll(JoinPolicy outer) {
        for (String option : List.of("default", "explicit-fast", "await")) {
            AtomicInteger calls = new AtomicInteger();
            TaskGroupResult<Void> result = runtime.group("outer", LIMIT)
                    .joinPolicy(outer)
                    .par(FIRST, direct, () -> {
                        GroupStart child = runtime.groupInheriting("child");
                        if (!option.equals("default")) {
                            child.joinPolicy(option.equals("await") ? JoinPolicy.AWAIT_ALL : JoinPolicy.FAIL_FAST);
                        }
                        IllegalArgumentException failure = new IllegalArgumentException("child");
                        TaskGroupResult<String> nested = child.par(FIRST, direct, () -> {
                                    throw failure;
                                })
                                .par(SECOND, direct, () -> "body-" + calls.incrementAndGet())
                                .combine(END, direct, values -> "end-" + calls.incrementAndGet())
                                .runAll();
                        assertSame(failure, nested.resultOf(FIRST).throwable());
                        if (option.equals("await")) {
                            assertEquals("body-1", nested.resultOf(SECOND).valueOrThrow());
                        } else {
                            assertEquals(
                                    CancellationReason.Kind.ABORTED_BY_FAIL_FAST,
                                    verifyNotNull(nested.resultOf(SECOND).cancellationReason())
                                            .kind());
                        }
                        assertEquals(
                                CancellationReason.Kind.ABORTED_BY_FAIL_FAST,
                                verifyNotNull(nested.resultOf(END).cancellationReason())
                                        .kind());
                        Checkpoints.checkpoint();
                        return "survived";
                    })
                    .runAll();
            assertEquals("survived", result.valuesOrThrow().valueOf(FIRST), option);
            assertEquals(option.equals("await") ? 1 : 0, calls.get(), option);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3})
    void failedDeadlineRegistrationRollsBackBeforeAnyHandoff(int timer) throws Exception {
        rejectTimerAt = timer;
        SettableFuture<String> request = SettableFuture.create();
        SettableFuture<String> pending = SettableFuture.create();
        CombinedGroupStep<String> step = runtime.group("rollback", LIMIT)
                .cancelOn(request)
                .binding(USER, "grant")
                .revokeBindingsOnClose()
                .par(FIRST, direct, budget(40), USER::get)
                .adopt(SOURCE, pending)
                .combine(END, direct, budget(60), values -> USER.get());
        assertSame(rejectedTimer, assertThrows(AssertionError.class, step::runAll));
        assertEquals(timer - 1, timers.size());
        assertTrue(pending.isCancelled());
        assertTrue(request.set("late signal"));
        assertTrue(handoffs.isEmpty());
        assertEquals(0, clock.pendingHandles());
        runtime.close();
        assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(2)));
    }
}
