package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.DEADLINE_EXCEEDED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.BatchAdmissionFixture.CountingExecutor;
import io.github.monadrome.parallelinscope.BatchAdmissionFixture.Terminal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Properties of {@code design/task-group-submission.md}. */
class TaskSubmissionPropertyTest {
    private static final ScopeLocal<String> KEY = ScopeLocal.named("key");

    private enum Failure {
        PREPARATION,
        REGISTRATION,
        DEADLINE
    }

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @EnumSource(Terminal.class)
    void startupFailureLeavesNoPreparedWorkOrLiveBindings(Terminal terminal) throws Exception {
        for (Failure stage : Failure.values()) {
            // A singleton puts the combine at the second preparation captured by the fixture.
            List<Integer> inputs = stage == Failure.PREPARATION && terminal == Terminal.COMBINE
                    ? Collections.singletonList(0)
                    : BatchAdmissionFixture.INPUT;
            CountingExecutor executor = new CountingExecutor();
            ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
            if (stage == Failure.DEADLINE) {
                timer.shutdown();
            }
            AtomicInteger calls = new AtomicInteger();
            List<Runnable> registered = new ArrayList<>();
            SettableFuture<Void> source = SettableFuture.create();
            Exception failure = new Exception(stage.name());
            SimpleForwardingListenableFuture<Void> tracking = new SimpleForwardingListenableFuture<Void>(source) {
                @Override
                public void addListener(Runnable listener, Executor listenerExecutor) {
                    registered.add(listener);
                    super.addListener(listener, listenerExecutor);
                    if (stage == Failure.REGISTRATION) {
                        PreparedStates.throwUnchecked(failure);
                    }
                }
            };
            List<ExecutionPhaseHintFuture<?>> prepared = new ArrayList<>();
            List<ResolvedBindings> grants = new ArrayList<>();
            try (ParRuntime runtime = ParRuntime.builder()
                            .register(BatchAdmissionFixture.ID, executor)
                            .timeoutScheduler(timer)
                            .build();
                    AutoCloseable ignored = PreparedStates.capturePreparations(
                            prepared, grants, stage == Failure.PREPARATION ? failure : null)) {
                Par par = runtime.par(BatchAdmissionFixture.ID);
                MappedBatch<Integer> mapped = par.batch("rollback", BatchAdmissionFixture.LIMIT)
                        .parallelism(1)
                        .cancelOn(tracking)
                        .binding(KEY, "bound")
                        .revokeBindingsOnClose()
                        .map(inputs, i -> calls.incrementAndGet());
                String input = stage.name();
                if (stage == Failure.DEADLINE) {
                    assertThrows(RejectedExecutionException.class, () -> terminal.run(par, mapped, calls), input);
                } else {
                    assertSame(
                            failure,
                            assertThrows(Exception.class, () -> terminal.run(par, mapped, calls), input),
                            input);
                }
                assertEquals(stage == Failure.PREPARATION ? 0 : 1, registered.size(), input);
                assertEquals(
                        stage == Failure.PREPARATION ? 1 : inputs.size() + (terminal == Terminal.COMBINE ? 1 : 0),
                        prepared.size(),
                        input);
                assertTrue(prepared.stream().allMatch(ExecutionPhaseHintFuture::isCancelled), input);
                for (ResolvedBindings grant : grants) {
                    assertThrows(IllegalStateException.class, () -> grant.find(KEY), input);
                }
                assertFalse(source.isDone(), input);
                if (stage != Failure.PREPARATION) {
                    // Completing the source now would drain the very listener whose retention matters.
                    BatchAdmissionFixture.assertRequestDetached(registered.get(0), input);
                }
                runtime.close();
                assertTrue(runtime.awaitQuiescence(Duration.ZERO), input);
                source.set(null);
                prepared.forEach(Runnable::run);
                assertEquals(0, calls.get(), input);
                assertEquals(0, executor.handoffs, input);
            } finally {
                executor.shutdownNow();
                timer.shutdownNow();
            }
        }
    }

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @Test
    void singleAndSingletonUseTheSameWorkAndDeadlineBoundaries() {
        try (BatchQueueFixture fixture = new BatchQueueFixture()) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> fixture.par.submit("single", () -> 1, TaskOptions.inheritTimeout()));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> fixture.par
                            .batchInheriting("batch")
                            .map(BatchQueueFixture.INPUT.subList(0, 1), i -> i)
                            .runAll());
            for (boolean reject : new boolean[] {false, true}) {
                for (boolean fail : new boolean[] {false, true}) {
                    for (Duration queued : ImmutableList.of(
                            Duration.ZERO,
                            BatchQueueFixture.LIMIT.minusNanos(1),
                            BatchQueueFixture.LIMIT,
                            BatchQueueFixture.LIMIT.plusNanos(1))) {
                        String input = "reject=" + reject + ", fail=" + fail + ", queued=" + queued;
                        fixture.queue.reset();
                        fixture.queue.rejectAt = reject ? 0 : -1;
                        AtomicInteger calls = new AtomicInteger();
                        IllegalArgumentException problem = new IllegalArgumentException();
                        java.util.function.Supplier<Integer> body = () -> {
                            calls.incrementAndGet();
                            if (fail) {
                                throw problem;
                            }
                            return 7;
                        };
                        TaskFuture<Integer> single =
                                fixture.par.submit("single", body::get, TaskOptions.timeout(BatchQueueFixture.LIMIT));
                        fixture.queue.attempts = 0;
                        TaskBatch<Integer> batch = fixture.par.submitBatch(
                                Collections.singleton(0), i -> body.get(), BatchQueueFixture.OPTIONS);
                        fixture.clock.advance(queued);
                        fixture.queue.accepted.forEach(Runnable::run);
                        assertTrue(single.isDone(), input);
                        assertTrue(batch.results().get(0).isDone(), input);
                        TaskTermination<Integer> one = verifyNotNull(single.termination());
                        TaskTermination<Integer> other =
                                batch.finish().results().get(0).termination();
                        assertEquals(one.kind(), other.kind(), input);
                        boolean expired = queued.compareTo(BatchQueueFixture.LIMIT) >= 0;
                        for (TaskTermination<Integer> outcome : ImmutableList.of(one, other)) {
                            if (reject) {
                                TerminationAssertions.assertSubmissionFailure(outcome);
                                assertSame(
                                        fixture.queue.rejection,
                                        verifyNotNull(outcome.failureCause())
                                                .cause()
                                                .getCause(),
                                        input);
                            } else if (expired) {
                                TerminationAssertions.assertCancelled(outcome, DEADLINE_EXCEEDED);
                            } else if (fail) {
                                TerminationAssertions.assertUserFailure(outcome);
                                assertSame(
                                        problem,
                                        verifyNotNull(outcome.failureCause()).cause(),
                                        input);
                            } else {
                                assertEquals(7, outcome.value(), input);
                            }
                        }
                        assertEquals(reject || expired ? 0 : 2, calls.get(), input);
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void immediateRejectionStopsOnlyTheEligibleSuffixUnderFailFast(JoinPolicy policy) throws Exception {
        try (GroupScheduleFixture fixture = new GroupScheduleFixture()) {
            for (boolean rejectFirst : new boolean[] {false, true}) {
                AtomicInteger entered = new AtomicInteger();
                Callable<String> body = () -> "call-" + entered.incrementAndGet();
                try (TaskGroup<String> group = fixture.runtime
                        .groupDraft("order", GroupScheduleFixture.LIMIT)
                        .joinPolicy(policy)
                        .par(GroupScheduleFixture.FIRST, rejectFirst ? fixture.reject : fixture.queued, body)
                        .adopt(GroupScheduleFixture.SOURCE, Futures.immediateFuture("source"))
                        .par(GroupScheduleFixture.SECOND, rejectFirst ? fixture.queued : fixture.reject, body)
                        .par(TaskKey.named("tail"), fixture.direct, body)
                        .combine(GroupScheduleFixture.END, fixture.direct, values -> body.call())
                        .submitAll()) {
                    boolean await = policy == JoinPolicy.AWAIT_ALL;
                    List<ParId> expected = rejectFirst
                            ? await
                                    ? List.of(
                                            GroupScheduleFixture.REJECT,
                                            GroupScheduleFixture.QUEUE,
                                            GroupScheduleFixture.DIRECT)
                                    : List.of(GroupScheduleFixture.REJECT)
                            : await
                                    ? List.of(
                                            GroupScheduleFixture.QUEUE,
                                            GroupScheduleFixture.REJECT,
                                            GroupScheduleFixture.DIRECT)
                                    : List.of(GroupScheduleFixture.QUEUE, GroupScheduleFixture.REJECT);
                    assertEquals(expected, fixture.handoffs);
                    assertEquals(!await, group.convergenceFuture().isDone());
                    fixture.commands.forEach(Runnable::run);
                    assertTrue(group.convergenceFuture().isDone());
                    TaskGroupResult<String> result = group.finish();
                    assertEquals(4, result.results().size());
                    assertEquals(await ? 2 : 0, entered.get());
                    assertEquals(
                            FailureCause.Kind.SUBMISSION_REJECTED,
                            verifyNotNull(result.resultOf(
                                                    rejectFirst
                                                            ? GroupScheduleFixture.FIRST
                                                            : GroupScheduleFixture.SECOND)
                                            .failureCause())
                                    .kind());
                    assertEquals(
                            await,
                            result.resultOf(rejectFirst ? GroupScheduleFixture.SECOND : GroupScheduleFixture.FIRST)
                                    .successful());
                    assertEquals(await, result.resultOf("tail").successful());
                    assertEquals(
                            !rejectFirst || await,
                            result.resultOf(GroupScheduleFixture.SOURCE).successful());
                    assertEquals(
                            CancellationReason.Kind.ABORTED_BY_FAIL_FAST,
                            verifyNotNull(result.resultOf(GroupScheduleFixture.END)
                                            .cancellationReason())
                                    .kind());
                    fixture.commands.clear();
                    fixture.handoffs.clear();
                }
            }
        }
    }

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3})
    void failedDeadlineRegistrationRollsBackBeforeAnyHandoff(int timer) throws Exception {
        try (GroupScheduleFixture fixture = new GroupScheduleFixture()) {
            fixture.rejectTimerAt = timer;
            SettableFuture<String> request = SettableFuture.create();
            SettableFuture<String> pending = SettableFuture.create();
            CombinedGroupStep<String> step = fixture.runtime
                    .group("rollback", GroupScheduleFixture.LIMIT)
                    .cancelOn(request)
                    .binding(GroupScheduleFixture.USER, "grant")
                    .revokeBindingsOnClose()
                    .par(
                            GroupScheduleFixture.FIRST,
                            fixture.direct,
                            GroupScheduleFixture.budget(40),
                            GroupScheduleFixture.USER::get)
                    .adopt(GroupScheduleFixture.SOURCE, pending)
                    .combine(
                            GroupScheduleFixture.END,
                            fixture.direct,
                            GroupScheduleFixture.budget(60),
                            values -> GroupScheduleFixture.USER.get());
            assertSame(fixture.rejectedTimer, assertThrows(AssertionError.class, step::runAll));
            assertEquals(timer - 1, fixture.timers.size());
            assertTrue(pending.isCancelled());
            assertTrue(request.set("late signal"));
            assertTrue(fixture.handoffs.isEmpty());
            assertEquals(0, fixture.clock.pendingHandles());
            fixture.runtime.close();
            assertTrue(fixture.runtime.awaitQuiescence(Duration.ofSeconds(2)));
        }
    }

    @Test
    @DisplayName("Recovery visits every task and reports each refusal without changing the startup error")
    void recoveryVisitsEveryTaskAndSuppressesEachDistinctCauseOnce() {
        try (ParRuntime runtime = ParRuntime.builder().build()) {
            for (int word = 0; word < 125; word++) {
                var original = new IllegalStateException("startup");
                var previous = new IllegalStateException("previous");
                original.addSuppressed(previous);
                Throwable[] failures = {
                    null, original, previous, new IllegalStateException("previous"), new AssertionError("error")
                };
                List<String> expected = new ArrayList<>();
                List<Integer> visits = new ArrayList<>();
                List<FailurePreservingFuture<?>> tasks = new ArrayList<>();
                int digits = word;
                for (int i = 0; i < 3; i++) {
                    Throwable error = failures[digits % 5];
                    digits /= 5;
                    if (error != null)
                        expected.add(
                                "Scope cleanup failed with " + error.getClass().getName());
                    int index = i;
                    tasks.add(new FailurePreservingFuture<Integer>() {
                        @Override
                        protected String pendingToString() {
                            return "item";
                        }

                        @Override
                        protected void interruptTask() {
                            visits.add(index);
                            if (error != null) PreparedStates.throwUnchecked(error);
                        }
                    });
                }
                var scope = new AbstractScope<Void, Void>(runtime, "prefix", ParRuntimeStats.Kind.GROUP) {
                    @Override
                    ScopeExit<Void, Void> start(ParRuntime.Admission admission) {
                        admission.afterFailure(() -> admission.cancelPrepared(tasks));
                        throw original;
                    }
                };
                try (var log = new FailureLog(ParRuntime.class)) {
                    assertSame(
                            original,
                            assertThrows(IllegalStateException.class, () -> scope.run((counts, result, timing) -> {})));
                    assertThat(log.messages()).as("word=%s", word).containsExactlyElementsOf(expected);
                }
                assertThat(visits).as("word=%s", word).containsExactly(0, 1, 2);
                assertThat(tasks)
                        .allSatisfy(task -> assertThat(task.isCancelled()).isTrue());
                assertThat(original.getSuppressed()).as("word=%s", word).containsExactly(previous);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failureClassificationDependsOnWhereTheSameThrowableEscapes(boolean handoff) throws Exception {
        for (Throwable failure : List.of(
                new RejectedExecutionException(), new IllegalStateException(), new Exception(), new AssertionError())) {
            String input = failure.getClass().getName();
            AtomicInteger calls = new AtomicInteger();
            PreparedTaskFixture prepared = new PreparedTaskFixture(() -> {
                calls.incrementAndGet();
                PreparedStates.throwUnchecked(failure);
                return null;
            });
            prepared.command.submitPrepared(command -> {
                if (handoff) PreparedStates.throwUnchecked(failure);
                else command.run();
            });
            assertEquals(handoff ? 0 : 1, calls.get(), input);
            assertEquals(handoff ? ExecutionState.SKIPPED : ExecutionState.EXITED, prepared.record.state(), input);
            assertTrue(prepared.command.callableReleased(), input);
            TaskExitObservation<Object> exit = verifyNotNull(Futures.getDone(prepared.task.completionFuture()));
            assertEquals(
                    handoff ? FailureCause.Kind.SUBMISSION_REJECTED : FailureCause.Kind.USER_CODE_FAILURE,
                    verifyNotNull(exit.termination().failureCause()).kind(),
                    input);
            assertSame(exit.failure(), prepared.task.failure(), input);
            if (handoff) {
                assertSame(
                        failure,
                        assertInstanceOf(SubmissionException.class, exit.failure())
                                .getCause(),
                        input);
                assertEquals(0, exit.startTimeNanos(), input);
                assertEquals(0, exit.endTimeNanos(), input);
            } else assertSame(failure, exit.failure(), input);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "cancel", "interrupt"})
    void rejectionClaimSurvivesTransportCancellationAndLateExecution(String event) throws Exception {
        for (boolean delayedRun : List.of(false, true)) {
            AtomicInteger calls = new AtomicInteger();
            PreparedTaskFixture prepared = new PreparedTaskFixture(calls::incrementAndGet);
            RejectedExecutionException cause = new RejectedExecutionException();
            assertTrue(prepared.command.claimSubmissionFailure(cause));
            SubmissionException recorded = verifyNotNull(prepared.command.submissionFailure());
            assertSame(cause, recorded.getCause());
            assertSame(recorded, prepared.task.failure());
            assertSame(
                    recorded,
                    verifyNotNull(Futures.getDone(prepared.task.completionFuture()))
                            .failure());
            assertFalse(prepared.task.isDone());
            boolean cancel = !event.equals("none");
            if (cancel) assertTrue(prepared.task.cancel(event.equals("interrupt")));
            if (delayedRun) prepared.command.run();
            prepared.command.settleSubmissionFailure();
            assertEquals(cancel, prepared.task.isCancelled());
            assertEquals(0, calls.get());
            assertEquals(ExecutionState.SKIPPED, prepared.record.state());
            ImmediateResult<Object> result = ImmediateResult.fromTask(prepared.task);
            assertTrue(verifyNotNull(result.failureCause()).submissionRejected());
            assertSame(recorded, result.throwable());
            assertSame(
                    recorded,
                    verifyNotNull(Futures.getDone(prepared.task.completionFuture()))
                            .failure());
        }
    }
}
