package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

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
        var second = new AssertionError("second");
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

        assertDrainedBeforeSuppression(cancel, work, first, second);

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
        var second = new AssertionError("aggregate");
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

        assertDrainedBeforeSuppression(parent::cancel, work, first, second);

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
    void sharedExpiryReachesTheNextCompletedSubmissionBeforeSuppression() throws Exception {
        var clock = new ManualClock();
        var scope = new CancellationToken(null, 7, clock.ticker(), clock.scheduler());
        var next = new CancellationToken(scope);
        var pending = SettableFuture.create();
        var submission = new SettlementPromise();
        var work = ScopeJoin.bind(scope, List.of(Futures.immediateVoidFuture()), pending, clock.scheduler());
        var nextWork = ScopeJoin.bind(next, List.of(Futures.immediateVoidFuture()), submission, clock.scheduler());
        var first = new AssertionError("submission");
        var second = new AssertionError("aggregate");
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
        assertDrainedBeforeSuppression(
                () -> CancellationToken.deliverExpiry(List.of(scope, next)), nextWork, first, second);

        assertThat(submission.wasInterrupted()).isTrue();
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
    void rethrowPreservesExistingFailuresAndAddsDistinctFailuresInOrder() {
        var errors = new CancellationToken.DeliveryErrors();
        var first = new AssertionError("first");
        var prior = new AssertionError("existing");
        var second = new AssertionError("second");
        var third = new AssertionError("third");
        first.addSuppressed(prior);

        for (var failure : List.of(first, prior, first, second, second, third)) {
            errors.record(failure);
        }

        assertThat(first.getSuppressed()).containsExactly(prior);
        assertThat(assertThrows(AssertionError.class, errors::rethrow)).isSameAs(first);
        assertThat(first.getSuppressed()).containsExactly(prior, second, third);
    }

    private static void assertDrainedBeforeSuppression(
            Runnable cancel, ListenableFuture<?> work, AssertionError first, AssertionError second) throws Exception {
        assertThat(work).isNotDone();
        var drained = new CountDownLatch(1);
        work.addListener(drained::countDown, Runnable::run);
        var executor = Executors.newSingleThreadExecutor();
        try {
            // Throwable.getSuppressed and addSuppressed both acquire this exact monitor.
            Future<AssertionError> outcome;
            synchronized (first) {
                outcome = executor.submit(() -> assertThrows(AssertionError.class, cancel::run));
                assertThat(drained.await(2, TimeUnit.SECONDS))
                        .as("parent work completed while the first error is locked")
                        .isTrue();
            }
            assertThat(outcome.get(2, TimeUnit.SECONDS)).isSameAs(first);
            assertThat(first.getSuppressed()).containsExactly(second);
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(3, TimeUnit.SECONDS)).isTrue();
        }
    }
}
