package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static io.github.monadrome.parallelinscope.CancellationFailureProbe.additional;
import static io.github.monadrome.parallelinscope.CancellationFailureProbe.listener;
import static io.github.monadrome.parallelinscope.CancellationFailureProbe.settlement;
import static io.github.monadrome.parallelinscope.CancellationFailureProbe.whileLocked;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.util.concurrent.AbstractFuture;
import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import io.github.monadrome.parallelinscope.CancellationTarget.Recovery;
import io.github.monadrome.parallelinscope.CancellationToken.State;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class TokenBindingDeliveryTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRequestBeforeAwaitAllBindingReleasesTheSubmissionAndAggregate(boolean expired) {
        ManualClock clock = new ManualClock();
        CancellationToken token = new CancellationToken(null, 7, clock.ticker());
        token.cancelOn(Futures.immediateVoidFuture());
        if (expired) {
            clock.advance(Duration.ofNanos(7));
        }
        SettlementPromise member = new SettlementPromise();
        SettlementPromise submission = new SettlementPromise();

        var all = ScopeJoin.bind(token, List.of(member), submission, clock.scheduler(), JoinPolicy.AWAIT_ALL);

        assertThat(token.state()).isEqualTo(State.CANCELLED);
        assertThat(token.cancelledByCaller()).isTrue();
        assertThat(member.wasInterrupted()).isTrue();
        assertThat(submission.wasInterrupted()).isTrue();
        assertThat(all).isCancelled();
        // With cancellation already delivered, neither path arms a timer. Check retention directly.
        assertThat(token).hasFieldOrPropertyWithValue("boundWork", null);
        assertThat(clock.pendingHandles()).isZero();
    }

    @Test
    void theWorkHandleReportsARefusalAfterNotifyingItsListeners() {
        var refusal = new SecurityException("interrupt denied");
        var token = CancellationToken.create();
        AbstractFuture<Void> member = new AbstractFuture<>() {
            @Override
            protected void interruptTask() {
                throw refusal;
            }
        };
        var submission = new SettlementPromise();
        var work = ScopeJoin.allWork(token, List.of(member), submission);
        assertThat(work.toString()).contains("status=PENDING", "signals=2");
        var completed = new ArrayList<Boolean>();
        work.addListener(() -> completed.add(submission.wasInterrupted()), Runnable::run);

        var recovery = new Recovery();
        assertThat(assertThrows(
                        SecurityException.class, () -> token.observeCancellation(recovery, () -> work.cancel(true))))
                .isSameAs(refusal);
        assertThat(recovery.failed).isTrue();
        assertThat(completed).containsExactly(true);
        assertThat(work.cancel(true)).isFalse();
    }

    @Test
    void directWorkCancellationReportsTheListenerErrorAfterCancellingBothInputs() {
        var member = new SettlementPromise();
        var submission = new SettlementPromise();
        var work = ScopeJoin.allWork(CancellationToken.create(), List.of(member), submission);
        var broken = new AssertionError("work listener");
        work.addListener(
                () -> {
                    throw broken;
                },
                Runnable::run);

        assertThat(assertThrows(AssertionError.class, () -> work.cancel(true))).isSameAs(broken);
        assertThat(member.wasInterrupted()).isTrue();
        assertThat(submission.wasInterrupted()).isTrue();
        assertThat(work.cancel(true)).isFalse();
    }

    @Test
    void aRaceRejectsAnImpossibleQuorumAndOnlyTheFirstCancellationWins() {
        var token = CancellationToken.create();
        var candidate = new SettlementPromise();
        var members = List.of(Task.of("only", token, candidate));
        assertThrows(IllegalArgumentException.class, () -> new QuorumRace(token, 2, members));
        var race = new QuorumRace(token, 1, members);

        assertThat(race.cancel(true)).isTrue();
        assertThat(candidate.wasInterrupted()).isTrue();
        assertThat(race.cancel(false)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void retiringTheTimerReportsAnIsolatedCleanupFailure(boolean completed) {
        var token = new CancellationToken(null, 7, new ManualClock().ticker());
        var failure = new IllegalStateException("timer cleanup");
        var member = PreparedStates.bindSingleton(token, Futures.immediateVoidFuture(), failingTimer(failure));
        try (var log = new FailureLog(CancellationToken.class)) {
            if (completed) {
                assertThat(member.set("ok")).isTrue();
                assertThat(token.state()).isEqualTo(State.COMPLETED);
            } else {
                token.cancel();
                assertThat(member).isCancelled();
            }
            assertThat(log.messages()).containsExactly(listener(failure));
            assertThat(log.records().get(0).getLevel()).isEqualTo(Level.WARNING);
        }
    }

    @Test
    void aBrokenEarlierWorkListenerCannotKeepTheCompletedTokensTimerAlive() {
        var clock = new ManualClock();
        var token = new CancellationToken(null, 7, clock.ticker());
        var failure = new AssertionError("submission listener");
        var work = failingCancellation(failure);
        token.bindOutcome(work, clock.scheduler(), commit -> {
            commit.tryCommit(State.COMPLETED);
            return Futures.immediateVoidFuture();
        });
        assertThat(clock.pendingHandles()).isOne();

        assertThat(assertThrows(Error.class, token::cancel)).isSameAs(failure);

        assertThat(work.wasInterrupted()).isTrue();
        assertThat(token.state()).isEqualTo(State.COMPLETED);
        assertThat(clock.pendingHandles()).isZero();
    }

    @Test
    void recoveryObservesAnIndependentTimerReleaseFailure() {
        var token = new CancellationToken(null, 7, new ManualClock().ticker());
        var failure = new AssertionError("release");
        var work = PreparedStates.bindSingleton(token, Futures.immediateVoidFuture(), failingTimer(failure));
        var recovery = new Recovery();

        Error thrown = assertThrows(Error.class, () -> token.observeCancellation(recovery, token::releaseDeadline));

        assertThat(thrown).isSameAs(failure);
        assertThat(recovery.failed).isTrue();
        assertThat(work.set("ok")).isTrue();
        assertThat(token.state()).isEqualTo(State.COMPLETED);
    }

    @Test
    void theLastSubmissionRetiresTheTimerAfterBusinessCompletion() {
        ManualClock clock = new ManualClock();
        CancellationToken token = new CancellationToken(null, 7, clock.ticker());
        SettlementPromise submission = new SettlementPromise();
        var all = ScopeJoin.bind(token, List.of(Futures.immediateVoidFuture()), submission, clock.scheduler());

        assertThat(token.state()).isEqualTo(State.COMPLETED);
        assertThat(all).isNotDone();
        assertThat(clock.pendingHandles()).isOne();
        assertThat(submission.set(null)).isTrue();
        assertThat(all).isDone().isNotCancelled();
        assertThat(clock.pendingHandles()).isZero();
    }

    @Test
    void aLosingCombineSkipLeavesCancellationToTheListenerPass() {
        CancellationToken token = CancellationToken.create();
        SettlementPromise member = new SettlementPromise();
        SettlementPromise combine = new SettlementPromise();
        SettlementPromise submission = new SettlementPromise();
        var all = ScopeJoin.bind(
                token, List.of(member, combine), submission, new ManualClock().scheduler(), JoinPolicy.AWAIT_ALL);
        List<Boolean> pending = new ArrayList<>();
        // The last mapper fails while the winning request is still notifying live aborts.
        member.addListener(
                () -> {
                    token.failFastCancel();
                    pending.add(!combine.isDone() && !submission.isDone());
                },
                Runnable::run);
        token.addStateListener(state -> member.setException(new IllegalStateException("mapper failed")));

        token.cancelFromCaller();

        assertThat(pending).containsExactly(true);
        assertThat(token.cancelledByCaller()).isTrue();
        assertThat(combine.wasInterrupted()).isTrue();
        assertThat(submission.wasInterrupted()).isTrue();
        assertThat(all).isCancelled();
    }

    @Test
    void childAndParentTimerErrorsReachRecoveryInDeliveryOrder() {
        ManualClock clock = new ManualClock();
        CancellationToken parent = new CancellationToken(null, 7, clock.ticker());
        CancellationToken child = new CancellationToken(parent, 3);
        Error outer = new Error("parent release");
        AssertionError inner = new AssertionError("child release");
        var outerTask = PreparedStates.bindSingleton(parent, Futures.immediateVoidFuture(), failingTimer(outer));
        var innerTask = PreparedStates.bindSingleton(child, Futures.immediateVoidFuture(), failingTimer(inner));
        Recovery recovery = new Recovery();

        try (var log = new FailureLog(CancellationToken.class)) {
            Error first = assertThrows(Error.class, () -> parent.observeCancellation(recovery, parent::cancel));

            assertThat(first).isSameAs(inner);
            assertThat(first.getSuppressed()).isEmpty();
            assertThat(log.messages()).containsExactly(additional(outer));
        }
        assertThat(recovery.failed).isTrue();
        assertThat(innerTask).isCancelled();
        assertThat(outerTask).isCancelled();
    }

    @Test
    void failFastReportsCheckedAlarmReleaseByTypeAfterDrainingWork() {
        var clock = new ManualClock();
        var token = new CancellationToken(null, 7, clock.ticker());
        var first = new SettlementPromise();
        var pending = new SettlementPromise();
        var timer = failingTimer(new IOException("private release"));
        try (var log = new FailureLog(AbstractFuture.class, FailurePreservingFuture.class, CancellationToken.class)) {
            var work = ScopeJoin.bind(
                    token, List.of(first, pending), Futures.immediateVoidFuture(), timer, JoinPolicy.FAIL_FAST);

            assertThat(first.setException(new IllegalArgumentException())).isTrue();

            assertThat(token.state()).isEqualTo(State.FAIL_FAST);
            assertThat(pending).isCancelled();
            assertThat(work).isDone();
            assertThat(log.messages()).containsExactly("Future listener dispatch failed with java.io.IOException");
        }
    }

    private static ScheduledExecutorService failingTimer(Throwable failure) {
        ScheduledExecutorService timer = mock(ScheduledExecutorService.class);
        ScheduledFuture<?> handle = mock(ScheduledFuture.class);
        when(timer.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
                .thenAnswer(call -> handle);
        when(handle.cancel(false)).thenAnswer(call -> {
            throw failure;
        });
        return timer;
    }

    @Test
    void anEscapingInterruptErrorCannotStrandListenersSubmissionOrTheSharedAlarm() throws Exception {
        ManualClock clock = new ManualClock();
        CancellationToken parent = new CancellationToken(null, 7, clock.ticker(), clock.scheduler());
        CancellationToken child = new CancellationToken(parent);
        var healthy = PreparedStates.bindSingleton(parent, Futures.immediateVoidFuture(), clock.scheduler());
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutionPhaseHintFuture<Void> task = ExecutionPhaseHintFuture.create(() -> {
            entered.countDown();
            release.await(10, TimeUnit.SECONDS);
            return null;
        });
        List<String> actions = new ArrayList<>();
        AssertionError refused = new AssertionError("interrupt denied");
        Thread worker = new Thread(task) {
            @Override
            public void interrupt() {
                actions.add("interrupt");
                throw refused;
            }
        };
        worker.setDaemon(true);
        SettlementPromise submission = new SettlementPromise();
        child.addStateListener(state -> actions.add("abort"));
        task.addListener(() -> actions.add("settled"), Runnable::run);
        var all = ScopeJoin.bind(child, List.of(task), submission, clock.scheduler(), JoinPolicy.AWAIT_ALL);
        Recovery recovery = new Recovery();
        worker.start();
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(clock.pendingHandles()).isOne();
            Error first = assertThrows(Error.class, () -> child.observeCancellation(recovery, child::cancel));
            assertThat(first).isSameAs(refused);
            assertAll(
                    () -> assertThat(recovery.failed).as("recovery").isTrue(),
                    () -> assertThat(task).isCancelled(),
                    () -> assertThat(submission.wasInterrupted())
                            .as("submission")
                            .isTrue(),
                    () -> assertThat(all).isCancelled(),
                    () -> assertThat(actions).containsExactly("abort", "interrupt", "settled"),
                    () -> assertThat(child).hasFieldOrPropertyWithValue("boundWork", null));
            assertThat(healthy).isNotDone();
            assertThat(clock.pendingHandles()).isOne();
            healthy.set("ok");
            assertThat(parent.state()).isEqualTo(State.COMPLETED);
            assertThat(clock.pendingHandles()).isZero();
        } finally {
            release.countDown();
            worker.join(5000);
        }
        assertThat(worker.isAlive()).isFalse();
    }

    @Test
    void aNonInterruptingWorkCancellationPreservesItsFlagThroughSubmission() {
        var member = new SettlementPromise();
        var submission = new SettlementPromise();
        var work = ScopeJoin.allWork(CancellationToken.create(), List.of(member), submission);

        assertThat(work.cancel(false)).isTrue();

        assertThat(member).isCancelled();
        assertThat(submission).isCancelled();
        assertThat(member.wasInterrupted()).isFalse();
        assertThat(submission.wasInterrupted()).isFalse();
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void twoRefusedInterruptsCannotStrandALaterMemberOrSubmission(JoinPolicy policy) throws Exception {
        var clock = new ManualClock();
        var token = new CancellationToken(null, 7, clock.ticker());
        var request = new SettlementPromise();
        token.cancelOn(request);
        var submission = new SettlementPromise();
        var entered = new CountDownLatch(3);
        var release = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        Callable<Void> block = () -> {
            entered.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException delivered) {
                interrupted.countDown();
                throw delivered;
            }
            return null;
        };
        var first = new AssertionError("first refusal");
        var second = new Error("second refusal");
        var members = List.of(
                ExecutionPhaseHintFuture.create(block),
                ExecutionPhaseHintFuture.create(block),
                ExecutionPhaseHintFuture.create(block));
        var workers = List.of(
                refusingWorker(members.get(0), first),
                refusingWorker(members.get(1), second),
                new Thread(members.get(2)));
        var all = ScopeJoin.bind(token, members, submission, clock.scheduler(), policy);
        var notified = new CountDownLatch(1);
        all.addListener(notified::countDown, Runnable::run);
        try (var log = new FailureLog(CancellationToken.class)) {
            workers.forEach(Thread::start);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(clock.pendingHandles()).isOne();

            Error failure = assertThrows(Error.class, () -> request.set(null));

            // Only the third worker accepts interruption. Keep the other two blocked through every check.
            assertAll(
                    () -> assertThat(failure).isSameAs(first),
                    () -> assertThat(failure.getSuppressed()).isEmpty(),
                    () -> assertThat(log.messages()).containsExactly(additional(second)),
                    () -> assertThat(token.cancelledByCaller()).isTrue(),
                    () -> assertThat(members)
                            .allSatisfy(member -> assertThat(member).isCancelled()),
                    () -> assertThat(interrupted.await(2, TimeUnit.SECONDS))
                            .as("third worker interrupted")
                            .isTrue(),
                    () -> assertThat(submission.wasInterrupted())
                            .as("submission")
                            .isTrue(),
                    () -> assertThat(all).isCancelled(),
                    () -> assertThat(notified.getCount())
                            .as("aggregate listener")
                            .isZero(),
                    () -> assertThat(clock.pendingHandles()).isZero());
        } finally {
            release.countDown();
            for (Thread worker : workers) {
                worker.join(2000);
            }
        }
        assertThat(workers).noneMatch(Thread::isAlive);
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aScopeLogsTheRefusalWithItsOwnTasksListenerError(JoinPolicy policy) throws Exception {
        var clock = new ManualClock();
        var token = new CancellationToken(null, 7, clock.ticker());
        var request = new SettlementPromise();
        token.cancelOn(request);
        var submission = new SettlementPromise();
        var refusal = new SecurityException("interrupt denied");
        var listenerError = new AssertionError("settlement");
        try (var workers = new PreparedStates.RefusingWorkers(refusal);
                var log = new FailureLog(CancellationToken.class, FailurePreservingFuture.class)) {
            var work = ScopeJoin.bind(token, workers.tasks, submission, clock.scheduler(), policy);
            var member = workers.tasks.get(0);
            // Attach after binding so the same task reaches its settlement observers first.
            member.addListener(
                    () -> {
                        throw listenerError;
                    },
                    Runnable::run);
            workers.start();
            assertThat(whileLocked(refusal, () -> request.set(null))).isTrue();
            assertThat(member.cancel(true)).isFalse();
            assertThat(log.messages()).containsExactly(settlement(listenerError), listener(refusal));
            assertThat(log.records())
                    .allSatisfy(record -> assertThat(record.getLevel()).isEqualTo(Level.WARNING));
            assertThat(refusal.getSuppressed()).isEmpty();
            assertThat(token.cancelledByCaller()).isTrue();
            assertThat(member).isCancelled();
            assertThat(submission.wasInterrupted()).isTrue();
            assertThat(work).isCancelled();
            assertThat(clock.pendingHandles()).isZero();
        }
    }

    @Test
    @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void raceRefusalsStayIndependentAfterAChildFails() throws Exception {
        var clock = new ManualClock();
        var token = new CancellationToken(null, 7, clock.ticker());
        var child = new CancellationToken(token, 7);
        var request = new SettlementPromise();
        token.cancelOn(request);
        var childError = new AssertionError("child");
        var first = new AssertionError("first candidate");
        var second = new Error("second candidate");
        var existing = new AssertionError("already suppressed by the candidate");
        first.addSuppressed(existing);
        var submission = new SettlementPromise();
        try (var outer = new PreparedStates.RefusingWorkers(first, second);
                var inner = new PreparedStates.RefusingWorkers(childError);
                var log = new FailureLog(CancellationToken.class)) {
            var candidates = new ArrayList<Task<Void>>();
            for (var task : outer.tasks) {
                candidates.add(Task.of("worker-" + candidates.size(), token, task));
            }
            var race = new QuorumRace(token, 1, candidates);
            race.bindRace(submission, clock.scheduler());
            ScopeJoin.bind(child, inner.tasks, new SettlementPromise(), clock.scheduler(), JoinPolicy.AWAIT_ALL);
            outer.start();
            inner.start();

            var thrown = assertThrows(AssertionError.class, () -> request.set(null));

            assertThat(thrown).isSameAs(childError);
            assertThat(thrown.getSuppressed()).isEmpty();
            assertThat(first.getSuppressed()).containsExactly(existing);
            assertThat(log.messages()).containsExactly(additional(first), additional(second));
            assertThat(outer.tasks).allSatisfy(task -> assertThat(task).isCancelled());
            assertThat(race.isCancelled()).isTrue();
            assertThat(submission.wasInterrupted()).isTrue();
        }
    }

    enum Binding {
        DIRECT,
        RACE,
        FAIL_FAST,
        AWAIT_ALL
    }

    @ParameterizedTest
    @CsvSource({
        "DIRECT, false, false", "DIRECT, false, true", "DIRECT, true, false", "DIRECT, true, true",
        "RACE, false, false", "RACE, false, true", "RACE, true, false", "RACE, true, true",
        "FAIL_FAST, false, false", "FAIL_FAST, false, true", "FAIL_FAST, true, false", "FAIL_FAST, true, true",
        "AWAIT_ALL, false, false", "AWAIT_ALL, false, true", "AWAIT_ALL, true, false", "AWAIT_ALL, true, true"
    })
    @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void mixedInterruptRefusalsRespectTheCallingBoundary(Binding binding, boolean runtimeFirst, boolean checked)
            throws Exception {
        var clock = new ManualClock();
        var token = new CancellationToken(null, 7, clock.ticker());
        var request = new SettlementPromise();
        // Guava logs checked exceptions from direct listeners. Run the captured callback
        // separately so the assertion observes what the library hands back to the signal.
        var callbacks = new ArrayList<Runnable>();
        token.cancelOn(new SimpleForwardingListenableFuture<Object>(request) {
            @Override
            public void addListener(Runnable listener, Executor executor) {
                super.addListener(() -> callbacks.add(() -> executor.execute(listener)), Runnable::run);
            }
        });
        var submission = new SettlementPromise();
        var runtime = new SecurityException("refused");
        Throwable escaping = checked ? new IOException("checked") : new AssertionError("error");
        var later = new Error("later");
        var last = new AssertionError("last");
        Throwable first = runtimeFirst ? runtime : escaping;
        Throwable second = runtimeFirst ? escaping : runtime;
        try (var workers = new PreparedStates.RefusingWorkers(first, second, later, last);
                var log = new FailureLog(CancellationToken.class)) {
            ListenableFuture<?> work;
            if (binding == Binding.DIRECT) {
                work = ScopeJoin.allWork(token, workers.tasks, submission);
            } else if (binding == Binding.RACE) {
                var candidates = new ArrayList<Task<Void>>();
                for (var task : workers.tasks) {
                    candidates.add(Task.of("worker-" + candidates.size(), token, task));
                }
                work = new QuorumRace(token, 1, candidates).bindRace(submission, clock.scheduler());
            } else {
                work = ScopeJoin.bind(
                        token, workers.tasks, submission, clock.scheduler(), JoinPolicy.valueOf(binding.name()));
            }
            var settled = new CountDownLatch(1);
            work.addListener(settled::countDown, Runnable::run);
            workers.start();

            if (binding != Binding.DIRECT) {
                assertThat(request.set(null)).isTrue();
                assertThat(callbacks).hasSize(1);
            }
            Throwable thrown = assertThrows(Throwable.class, () -> {
                if (binding == Binding.DIRECT) {
                    work.cancel(true);
                } else {
                    callbacks.get(0).run();
                }
            });

            if (binding == Binding.DIRECT) {
                assertThat(thrown).isSameAs(first);
                assertThat(log.messages()).containsExactly(additional(second), additional(later), additional(last));
            } else {
                assertThat(thrown).isSameAs(escaping);
                assertThat(log.messages()).containsExactly(listener(runtime), additional(later), additional(last));
                assertThat(token.cancelledByCaller()).isTrue();
            }
            assertThat(thrown.getSuppressed()).isEmpty();
            assertThat(runtime.getSuppressed()).isEmpty();
            assertThat(escaping.getSuppressed()).isEmpty();
            assertThat(workers.tasks).allSatisfy(task -> assertThat(task).isCancelled());
            assertThat(submission.wasInterrupted()).isTrue();
            assertThat(work).isCancelled();
            assertThat(settled.getCount()).isZero();
            assertThat(clock.pendingHandles()).isZero();
        }
    }

    private static Thread refusingWorker(Runnable task, Error refusal) {
        return new Thread(task) {
            @Override
            public void interrupt() {
                throw refusal;
            }
        };
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void aRefusalOnAnAlreadyCancelledBridgeCannotStrandNewWork(JoinPolicy policy) {
        var token = CancellationToken.create();
        token.cancel();
        var first = new AssertionError("business");
        var later = new AssertionError("submission");
        var sibling = new SettlementPromise();
        var submission = failingCancellation(later);
        var members = List.of(failingCancellation(first), sibling);
        var timer = new ManualClock().scheduler();

        try (var log = new FailureLog(ParRuntime.class)) {
            Error failure = assertThrows(Error.class, () -> ScopeJoin.bind(token, members, submission, timer, policy));

            assertThat(failure).isSameAs(first);
            assertThat(failure.getSuppressed()).isEmpty();
            assertThat(log.messages())
                    .containsExactly(
                            "Scope cleanup failed with " + later.getClass().getName());
        }
        assertThat(sibling.wasInterrupted()).isTrue();
        assertThat(submission.wasInterrupted()).isTrue();
        assertThat(token).hasFieldOrPropertyWithValue("boundWork", null);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aDecidingListenerReportsACheckedInterruptRefusalByType(int quorum) throws Exception {
        var clock = new ManualClock();
        var token = new CancellationToken(null, 7, clock.ticker(), clock.scheduler());
        var submission = new SettlementPromise();
        var refusal = new IOException("worker detail");
        var decision = ExecutionPhaseHintFuture.<Void>create(() -> {
            if (quorum == 1) {
                return null;
            }
            throw new IllegalArgumentException("mapper");
        });
        try (var workers = new PreparedStates.RefusingWorkers(refusal);
                var log = new FailureLog(AbstractFuture.class, FailurePreservingFuture.class)) {
            var sibling = workers.tasks.get(0);
            var tasks = List.of(Task.of("decision", token, decision), Task.of("sibling", token, sibling));
            if (quorum == 0) {
                ScopeJoin.bind(token, tasks, submission, clock.scheduler());
            } else {
                new QuorumRace(token, quorum, tasks).bindRace(submission, clock.scheduler());
            }
            workers.start();
            decision.run();

            assertThat(token.state()).isEqualTo(quorum == 1 ? State.QUORUM_REACHED : State.FAIL_FAST);
            assertThat(sibling).isCancelled();
            assertThat(submission.wasInterrupted()).isTrue();
            assertThat(clock.pendingHandles()).isZero();
            assertThat(log.messages()).containsExactly("Future listener dispatch failed with java.io.IOException");
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void descendantFailureCannotSkipTheDecidingDrain(int quorum) {
        var clock = new ManualClock();
        var parent = new CancellationToken(null, 7, clock.ticker(), clock.scheduler());
        var child = new CancellationToken(parent);
        var refusal = new AssertionError("nested cancellation");
        var nested = failingCancellation(refusal);
        ScopeJoin.bind(child, List.of(nested), Futures.immediateVoidFuture(), clock.scheduler(), JoinPolicy.AWAIT_ALL);

        var decision = new SettlementPromise();
        var loser = new SettlementPromise();
        var later = new AssertionError("submission");
        var submission = failingCancellation(later);
        var members = List.of(Task.of("decision", parent, decision), Task.of("loser", parent, loser));
        var events = new ArrayList<String>();
        loser.addListener(() -> events.add("drain"), Runnable::run);
        try (var log = new FailureLog(CancellationToken.class)) {
            if (quorum == 0) {
                ScopeJoin.bind(parent, members, submission, clock.scheduler());
                assertThat(assertThrows(Error.class, () -> decision.setException(new IllegalStateException())))
                        .isSameAs(refusal);
            } else {
                var race = new QuorumRace(parent, quorum, members);
                race.addListener(() -> events.add("publish"), Runnable::run);
                race.bindRace(submission, clock.scheduler());
                if (quorum == 1) {
                    decision.set("winner");
                } else {
                    decision.setException(new IllegalStateException());
                }
            }
            assertThat(log.messages()).containsExactly(additional(later));
        }

        assertThat(parent.state()).isEqualTo(quorum == 1 ? State.QUORUM_REACHED : State.FAIL_FAST);
        assertThat(child.state()).isEqualTo(State.PROPAGATED_CANCELLED);
        assertThat(nested.wasInterrupted()).isTrue();
        assertThat(events).containsExactlyElementsOf(quorum == 0 ? List.of("drain") : List.of("publish", "drain"));
        assertThat(loser.wasInterrupted()).isTrue();
        assertThat(submission.wasInterrupted()).isTrue();
        assertThat(refusal.getSuppressed()).isEmpty();
        assertThat(clock.pendingHandles()).isZero();
    }

    @Test
    @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void anAwaitAllCombineListenerReportsACheckedDescendantRefusalByType() throws Exception {
        var mapperFailure = new IllegalArgumentException("mapper");
        try (var fixture = new BatchCombineFixture();
                var workers = new PreparedStates.RefusingWorkers(new IOException("worker detail"));
                var log = new FailureLog(AbstractFuture.class, FailurePreservingFuture.class)) {
            workers.start();
            // Under await-all the combine listener owns cancellation of the skipped terminal.
            var result = fixture.map
                    .batch("combine", BatchCombineFixture.LIMIT)
                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                    .map(List.of(1), ignored -> {
                        var parent = verifyNotNull(TaskExecutionContext.current())
                                .multiTaskContext()
                                .cancellationToken();
                        ScopeJoin.bind(
                                new CancellationToken(parent),
                                workers.tasks,
                                Futures.immediateVoidFuture(),
                                fixture.clock.scheduler(),
                                JoinPolicy.AWAIT_ALL);
                        throw mapperFailure;
                    })
                    .combine(fixture.combine, List::size)
                    .runAll();

            assertThat(result.termination().failure()).isSameAs(mapperFailure);
            TerminationAssertions.assertCancelled(
                    result.terminalResult().termination(), CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
            assertThat(fixture.combiner.commands).isEmpty();
            assertThat(workers.tasks.get(0)).isCancelled();
            assertThat(log.messages()).containsExactly("Future listener dispatch failed with java.io.IOException");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void skippedCombineStillDrainsAfterADescendantRefusesInterruption(boolean checked) {
        var clock = new ManualClock();
        var parent = new CancellationToken(null, 7, clock.ticker(), clock.scheduler());
        var child = new CancellationToken(parent);
        Throwable first = checked ? new IOException("nested") : new AssertionError("nested");
        var later = new AssertionError("submission");
        var task = new FailurePreservingFuture<Void>() {
            @Override
            protected void interruptTask() {
                PreparedStates.throwUnchecked(first);
            }

            @Override
            protected String pendingToString() {
                return "nested";
            }
        };
        var settled = new CountDownLatch(1);
        task.addListener(settled::countDown, Runnable::run);
        var sibling = new SettlementPromise();
        ScopeJoin.bind(
                child, List.of(task, sibling), Futures.immediateVoidFuture(), clock.scheduler(), JoinPolicy.AWAIT_ALL);

        var mapper = new SettlementPromise();
        var combine = new SettlementPromise();
        var submission = failingCancellation(later);
        ScopeJoin.bind(parent, List.of(mapper, combine), submission, clock.scheduler(), JoinPolicy.AWAIT_ALL);
        // The mapper is cancelled without interrupting the nested execution it started.
        assertThat(mapper.cancel(false)).isTrue();

        Throwable thrown;
        try (var log = new FailureLog(CancellationToken.class)) {
            thrown = assertThrows(Throwable.class, parent::failFastCancel);
            assertThat(log.messages()).containsExactly(additional(later));
        }

        assertAll(
                () -> assertThat(thrown).isSameAs(first),
                () -> assertThat(settled.getCount()).as("nested listener").isZero(),
                () -> assertThat(sibling.wasInterrupted()).as("sibling").isTrue(),
                () -> assertThat(combine.wasInterrupted()).as("combine").isTrue(),
                () -> assertThat(submission.wasInterrupted()).as("submission").isTrue(),
                () -> assertThat(first.getSuppressed()).isEmpty(),
                () -> assertThat(parent.state()).isEqualTo(State.FAIL_FAST),
                () -> assertThat(clock.pendingHandles()).isZero());
    }

    @Test
    void cancellationReportsBothHandleErrorsBeforeTheTimerError() {
        var token = new CancellationToken(null, 7, new ManualClock().ticker());
        var bridgeError = new AssertionError("business");
        var workError = new AssertionError("submission");
        var timerError = new Error("timer");
        var business = failingCancellation(bridgeError);
        var work = failingCancellation(workError);
        var bound = token.bindOutcome(work, failingTimer(timerError), commit -> business);

        try (var log = new FailureLog(CancellationToken.class)) {
            Error first = assertThrows(Error.class, token::cancel);

            assertThat(first).isSameAs(bridgeError);
            assertThat(first.getSuppressed()).isEmpty();
            assertThat(log.messages()).containsExactly(additional(workError), additional(timerError));
        }
        assertThat(business.wasInterrupted()).isTrue();
        assertThat(bound).isCancelled();
        assertThat(work.wasInterrupted()).isTrue();
        assertThat(token).hasFieldOrPropertyWithValue("boundWork", null);
    }

    @Test
    void cancellingAParentDrainsTheSubmissionWithoutAbortingItsCompletedChild() {
        var parent = new CancellationToken();
        var child = new CancellationToken(parent);
        var submission = new SettlementPromise();
        var hooks = new CancellationHooks(child, "settled");
        var aborts = new AtomicInteger();
        hooks.addAbort(aborts::incrementAndGet);
        try {
            var work = ScopeJoin.bind(
                    child, List.of(Futures.immediateVoidFuture()), submission, new ManualClock().scheduler());
            assertThat(child.state()).isEqualTo(State.COMPLETED);
            assertThat(work).isNotDone();
            assertThat(parent.linkedChildCount()).isOne();

            parent.cancel();

            assertThat(submission.isCancelled()).isTrue();
            assertThat(child.state()).isEqualTo(State.COMPLETED);
            assertThat(aborts).hasValue(0);
        } finally {
            hooks.close();
        }
    }

    @Test
    void anErrorStoppingACompletedChildCannotSkipTheParentsOwnWork() {
        var clock = new ManualClock();
        var parent = new CancellationToken(null, 7, clock.ticker(), clock.scheduler());
        var child = new CancellationToken(parent);
        var failure = new AssertionError("completed child");
        var pending = failingCancellation(failure);
        var healthy = PreparedStates.bindSingleton(parent, Futures.immediateVoidFuture(), clock.scheduler());
        var bound = ScopeJoin.bind(child, List.of(Futures.immediateVoidFuture()), pending, clock.scheduler());
        assertThat(child.state()).isEqualTo(State.COMPLETED);
        assertThat(bound).isNotDone();

        assertThat(assertThrows(Error.class, parent::cancel)).isSameAs(failure);

        assertThat(healthy).isCancelled();
        assertThat(pending.wasInterrupted()).isTrue();
        assertThat(child.state()).isEqualTo(State.COMPLETED);
        assertThat(clock.pendingHandles()).isZero();
    }

    @Test
    void expiryStillReachesACompletedScopeAfterItsIndependentChildThrows() {
        var clock = new ManualClock();
        var parent = new CancellationToken(null, 7, clock.ticker(), clock.scheduler());
        var pending = new SettlementPromise();
        var bound = ScopeJoin.bind(parent, List.of(Futures.immediateVoidFuture()), pending, clock.scheduler());
        assertThat(parent.state()).isEqualTo(State.COMPLETED);
        assertThat(bound).isNotDone();
        var child = new CancellationToken(parent);
        var failure = new AssertionError("child");
        var business = failingCancellation(failure);
        var work = child.bindOutcome(new SettlementPromise(), clock.scheduler(), commit -> business);

        assertThat(assertThrows(Error.class, () -> clock.advance(Duration.ofNanos(7))))
                .isSameAs(failure);

        assertThat(child.state()).isEqualTo(State.TIMEOUT);
        assertThat(work).isCancelled();
        assertThat(parent.state()).isEqualTo(State.COMPLETED);
        assertThat(pending.wasInterrupted()).isTrue();
        assertThat(bound).isCancelled();
        assertThat(clock.pendingHandles()).isZero();
    }

    private static SettlementPromise failingCancellation(Error failure) {
        var promise = new SettlementPromise();
        promise.addListener(
                () -> {
                    throw failure;
                },
                Runnable::run);
        return promise;
    }

    @Test
    void anIsolatedInterruptFailureStillReachesRecoveryAndAllowsSubmissionCancellation() {
        CancellationToken token = CancellationToken.create();
        AbstractFuture<Void> member = new AbstractFuture<>() {
            @Override
            protected void interruptTask() {
                throw new SecurityException("interrupt denied");
            }
        };
        SettlementPromise submission = new SettlementPromise();
        var all =
                ScopeJoin.bind(token, List.of(member), submission, new ManualClock().scheduler(), JoinPolicy.AWAIT_ALL);
        Recovery recovery = new Recovery();

        token.observeCancellation(recovery, token::cancel);

        assertThat(recovery.failed).isTrue();
        assertThat(member).isCancelled();
        assertThat(submission.wasInterrupted()).isTrue();
        assertThat(all).isCancelled();
    }
}
