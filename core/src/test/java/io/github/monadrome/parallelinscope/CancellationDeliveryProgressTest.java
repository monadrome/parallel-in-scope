package io.github.monadrome.parallelinscope;

import static io.github.monadrome.parallelinscope.CancellationFailureProbe.additional;
import static io.github.monadrome.parallelinscope.CancellationFailureProbe.whileLocked;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class CancellationDeliveryProgressTest {
    enum Trigger {
        REQUEST,
        EXPIRY,
        FAIL_FAST,
        SKIP_COMBINE
    }

    @ParameterizedTest
    @EnumSource
    void childErrorsCannotHoldUpTheParentsDrain(Trigger trigger) throws Exception {
        var clock = new ManualClock();
        var parent = new CancellationToken(null, 7, clock.ticker(), clock.scheduler());
        var decision = new SettlementPromise();
        var remaining = new SettlementPromise();
        var submission = new SettlementPromise();
        var policy = trigger == Trigger.SKIP_COMBINE ? JoinPolicy.AWAIT_ALL : JoinPolicy.FAIL_FAST;
        var work = ScopeJoin.bind(parent, List.of(decision, remaining), submission, clock.scheduler(), policy);
        var first = new AssertionError("first");
        var second = new Error("second");
        // The tree does not prescribe sibling order. Assign the errors in notification order.
        var refusals = List.of(first, second).iterator();
        for (int i = 0; i < 2; i++) {
            var task = PreparedStates.bindSingleton(
                    new CancellationToken(parent), Futures.immediateVoidFuture(), clock.scheduler());
            task.addListener(
                    () -> {
                        throw refusals.next();
                    },
                    Runnable::run);
        }
        if (trigger == Trigger.SKIP_COMBINE) {
            assertThat(decision.cancel(false)).isTrue();
        }
        Runnable cancel;
        if (trigger == Trigger.REQUEST) {
            cancel = parent::cancelFromCaller;
        } else if (trigger == Trigger.EXPIRY) {
            cancel = () -> clock.advance(Duration.ofNanos(7));
        } else if (trigger == Trigger.FAIL_FAST) {
            cancel = () -> decision.setException(new IllegalStateException("trigger"));
        } else {
            cancel = parent::failFastCancel;
        }

        assertCancellationCompletesWhileLocked(cancel, work, first, second);

        assertThat(remaining.wasInterrupted()).isTrue();
        assertThat(submission.wasInterrupted()).isTrue();
        assertThat(clock.pendingHandles()).isZero();
    }

    @ParameterizedTest
    @EnumSource
    void completedChildHandoffCannotDelayParentCancellation(JoinPolicy policy) throws Exception {
        assertChildHandoff(policy, true);
    }

    @Test
    void reentrantFailFastDrainCannotDelayParentCancellation() throws Exception {
        assertChildHandoff(JoinPolicy.FAIL_FAST, false);
    }

    private static void assertChildHandoff(JoinPolicy policy, boolean completed) throws Exception {
        var timer = new ManualClock().scheduler();
        var parent = CancellationToken.create();
        var child = new CancellationToken(parent);
        var parentTask = new SettlementPromise();
        var parentSubmission = new SettlementPromise();
        var work = ScopeJoin.bind(parent, List.of(parentTask), parentSubmission, timer, policy);
        var pending = SettableFuture.create();
        var member = new SettlementPromise();
        if (completed) {
            member.set(null);
        }
        var handoff = ScopeJoin.bind(child, List.of(member), pending, timer, policy);
        var first = new AssertionError("submission");
        var second = new Error("aggregate");
        pending.addListener(
                () -> {
                    throw first;
                },
                Runnable::run);
        handoff.addListener(
                () -> {
                    throw second;
                },
                Runnable::run);
        assertThat(child.state())
                .isEqualTo(completed ? CancellationToken.State.COMPLETED : CancellationToken.State.RUNNING);
        assertThat(handoff).isNotDone();

        assertCancellationCompletesWhileLocked(parent::cancel, work, first, second);

        assertThat(parentTask.wasInterrupted()).isTrue();
        assertThat(parentSubmission.wasInterrupted()).isTrue();
        assertThat(pending).isCancelled();
        assertThat(handoff).isCancelled();
        assertThat(member.wasInterrupted()).isEqualTo(!completed);
        assertThat(child.state())
                .isEqualTo(
                        completed ? CancellationToken.State.COMPLETED : CancellationToken.State.PROPAGATED_CANCELLED);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("Shared expiry completes every submission while the first failure is locked")
    void sharedExpiryReachesTheNextCompletedSubmissionBeforeSuppression() throws Exception {
        var clock = new ManualClock();
        var scope = new CancellationToken(null, 7, clock.ticker(), clock.scheduler());
        var next = new CancellationToken(scope);
        var pending = SettableFuture.create();
        var submission = new SettlementPromise();
        var work = ScopeJoin.bind(scope, List.of(Futures.immediateVoidFuture()), pending, clock.scheduler());
        var nextWork = ScopeJoin.bind(next, List.of(Futures.immediateVoidFuture()), submission, clock.scheduler());
        var first = new AssertionError("submission");
        var second = new Error("aggregate");
        pending.addListener(
                () -> {
                    throw first;
                },
                Runnable::run);
        work.addListener(
                () -> {
                    throw second;
                },
                Runnable::run);
        assertThat(scope.state()).isEqualTo(CancellationToken.State.COMPLETED);
        assertThat(next.state()).isEqualTo(CancellationToken.State.COMPLETED);
        assertThat(clock.pendingHandles()).isOne();

        // Supply the alarm snapshot explicitly so the throwing participant always goes first.
        assertCancellationCompletesWhileLocked(
                () -> CancellationToken.deliverExpiry(List.of(scope, next)), nextWork, first, second);

        assertThat(submission.wasInterrupted()).isTrue();
        assertThat(clock.pendingHandles()).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void priorChildFailureKeepsSubmissionAndAggregateDiagnosticsInOrder(boolean completed) {
        var clock = new ManualClock();
        var parent = new CancellationToken(null, 7, clock.ticker(), clock.scheduler());
        var child = new CancellationToken(parent);
        var task = PreparedStates.bindSingleton(child, Futures.immediateVoidFuture(), clock.scheduler());
        var member = new SettlementPromise();
        if (completed) {
            member.set(null);
        }
        var submission = new SettlementPromise();
        var work = ScopeJoin.bind(parent, List.of(member), submission, clock.scheduler(), JoinPolicy.FAIL_FAST);
        var first = new AssertionError("child");
        var second = new Error("submission");
        var third = new AssertionError("aggregate");
        task.addListener(
                () -> {
                    throw first;
                },
                Runnable::run);
        submission.addListener(
                () -> {
                    throw second;
                },
                Runnable::run);
        work.addListener(
                () -> {
                    throw third;
                },
                Runnable::run);

        // A nested collector would report the aggregate before returning the submission failure.
        try (var log = new FailureLog(CancellationToken.class)) {
            var thrown = assertThrows(AssertionError.class, () -> {
                if (completed) {
                    CancellationToken.deliverExpiry(List.of(child, parent));
                } else {
                    parent.cancel();
                }
            });
            assertThat(thrown).isSameAs(first);
            assertThat(first.getSuppressed()).isEmpty();
            assertThat(log.messages()).containsExactly(additional(second), additional(third));
        }
        assertThat(task).isCancelled();
        assertThat(submission.wasInterrupted()).isTrue();
        assertThat(work).isCancelled();
        assertThat(clock.pendingHandles()).isZero();
    }

    @Test
    void aConcurrentDecisionReportsItsOwnErrorsWhileTheBridgeIsPaused() throws Exception {
        var token = CancellationToken.create();
        var decision = new SettlementPromise();
        var remaining = new SettlementPromise();
        var submission = SettableFuture.create();
        var work = ScopeJoin.bind(token, List.of(decision, remaining), submission, new ManualClock().scheduler());
        var refusal = new AssertionError("submission");
        submission.addListener(
                () -> {
                    throw refusal;
                },
                Runnable::run);
        var paused = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        TokenPublicationGate.beforeDelegateCancellation(token, () -> {
            paused.countDown();
            SettleSignallingExecutor.await(release);
        });

        var executor = Executors.newSingleThreadExecutor();
        try {
            var cancellation = executor.submit(token::cancel);
            try {
                SettleSignallingExecutor.await(paused);
                assertThat(assertThrows(AssertionError.class, () -> decision.setException(new IllegalStateException())))
                        .isSameAs(refusal);
                assertThat(remaining.wasInterrupted()).isTrue();
                assertThat(work).isDone();
            } finally {
                release.countDown();
            }
            cancellation.get(2, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(3, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    @org.junit.jupiter.api.DisplayName(
            "Each broadcast preserves existing exceptions and reports repeated failures in order")
    void rethrowPreservesExistingFailuresAndAddsDistinctFailuresInOrder() {
        var first = new AssertionError("first");
        var prior = new IllegalStateException("existing");
        var second = new Error("second");
        var third = new AssertionError("third");
        first.addSuppressed(prior);

        // Each broadcast sees its own occurrences, even if a dependency reuses a throwable.
        try (var log = new FailureLog(CancellationToken.class)) {
            var errors = new CancellationToken.DeliveryErrors();
            for (var failure : List.of(first, prior, first, second, second, third)) {
                errors.record(failure);
            }
            assertThat(first.getSuppressed()).containsExactly(prior);
            assertThat(assertThrows(AssertionError.class, errors::rethrow)).isSameAs(first);
            assertThat(first.getSuppressed()).containsExactly(prior);
            assertThat(log.messages())
                    .containsExactly(
                            additional(prior),
                            additional(first),
                            additional(second),
                            additional(second),
                            additional(third));
        }
        try (var log = new FailureLog(CancellationToken.class)) {
            var next = new CancellationToken.DeliveryErrors();
            next.record(first);
            next.record(second);
            assertThat(assertThrows(AssertionError.class, next::rethrow)).isSameAs(first);
            assertThat(first.getSuppressed()).containsExactly(prior);
            assertThat(log.messages()).containsExactly(additional(second));
        }
    }

    private static void assertCancellationCompletesWhileLocked(
            Runnable cancel, ListenableFuture<?> work, AssertionError first, Error second) throws Exception {
        assertThat(work).isNotDone();
        var drained = new CountDownLatch(1);
        work.addListener(drained::countDown, Runnable::run);
        try (var log = new FailureLog(CancellationToken.class)) {
            var thrown = whileLocked(first, () -> {
                var failure = assertThrows(AssertionError.class, cancel::run);
                assertThat(drained.getCount())
                        .as("parent work drained before cancellation returned")
                        .isZero();
                return failure;
            });
            assertThat(thrown).isSameAs(first);
            assertThat(first.getSuppressed()).isEmpty();
            assertThat(log.messages()).containsExactly(additional(second));
        }
    }
}
