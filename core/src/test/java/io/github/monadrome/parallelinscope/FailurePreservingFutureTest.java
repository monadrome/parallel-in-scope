package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static io.github.monadrome.parallelinscope.CancellationFailureProbe.settlement;
import static io.github.monadrome.parallelinscope.CancellationFailureProbe.whileLocked;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.common.util.concurrent.AbstractFuture;
import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.ListenableFuture;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class FailurePreservingFutureTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aListenerAddedDuringHandoffReportsOnlyTheFailureType(boolean rejected) {
        var task = ExecutionPhaseHintFuture.create(() -> 1);
        var calls = new AtomicInteger();
        Executor executor = rejected
                ? command -> {
                    throw new RejectedExecutionException("executor detail");
                }
                : Runnable::run;
        task.submitPrepared(command -> ((ListenableFuture<?>) command)
                .addListener(
                        () -> {
                            calls.incrementAndGet();
                            throw new IllegalArgumentException("listener detail");
                        },
                        executor));
        var later = new AtomicInteger();
        task.addListener(later::incrementAndGet, directExecutor());

        // Capture Guava's JUL channel too. Its default formatter prints the original exception.
        try (var log = new FailureLog(AbstractFuture.class, FailurePreservingFuture.class)) {
            assertThat(task.cancel(true)).isTrue();
            assertThat(calls).hasValue(rejected ? 0 : 1);
            assertThat(later).hasValue(1);
            Class<?> type = rejected ? RejectedExecutionException.class : IllegalArgumentException.class;
            assertThat(log.messages()).containsExactly("Future listener dispatch failed with " + type.getName());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void settlementBetweenRegistrationCheckAndInsertionBelongsToTheOtherCaller(boolean cancelled) {
        var task = new SettlementPromise();
        var recovery = new CancellationTarget.Recovery();
        var worker = Executors.newSingleThreadExecutor();
        // Interpose at the exact point where a still-pending task has been selected as the
        // listener target and Guava has yet to insert the listener.
        var sink = new SimpleForwardingListenableFuture<Object>(task) {
            @Override
            public void addListener(Runnable action, Executor executor) {
                var settled = worker.submit(() -> cancelled ? task.cancel(true) : task.set(1));
                try {
                    assertThat(settled.get(3, TimeUnit.SECONDS)).isTrue();
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
                super.addListener(action, executor);
            }
        };
        try (var log = new FailureLog(FailurePreservingFuture.class)) {
            task.observeCancellation(
                    recovery,
                    () -> FailurePreservingFuture.registerListener(
                            sink,
                            () -> {},
                            command -> {
                                throw new RejectedExecutionException();
                            },
                            task));

            assertThat(recovery.failed).isFalse();
            assertThat(log.messages())
                    .containsExactly(
                            "Future listener dispatch failed with java.util.concurrent.RejectedExecutionException");
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void aConcurrentRegistrationCannotChargeTheThreadDeliveringCancellation() throws Exception {
        var task = new SettlementPromise();
        var owner = new CancellationTarget.Recovery();
        var registering = Executors.newSingleThreadExecutor();
        // This listener holds the recovery caller in the winning dispatch. A second caller
        // reaches Guava with a target selected just before the cancellation.
        task.addListener(
                () -> {
                    var registered = registering.submit(() -> FailurePreservingFuture.registerListener(
                            task,
                            () -> {
                                throw new IllegalArgumentException();
                            },
                            directExecutor(),
                            task));
                    try {
                        registered.get(3, TimeUnit.SECONDS);
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                },
                directExecutor());
        try (var log = new FailureLog(FailurePreservingFuture.class)) {
            task.observeCancellation(owner, () -> task.cancel(true));
            assertThat(owner.failed).isFalse();
            assertThat(log.messages())
                    .containsExactly("Future listener dispatch failed with java.lang.IllegalArgumentException");
        } finally {
            registering.shutdownNow();
        }
    }

    @Test
    @SuppressWarnings("NullAway") // Pass an invalid executor to exercise the runtime check.
    void aMissingExecutorFailsAtRegistration() {
        var task = ExecutionPhaseHintFuture.create(() -> 1);
        assertThrows(NullPointerException.class, () -> task.addListener(() -> {}, null));
        assertThat(task.isDone()).isFalse();
    }

    @Test
    void aLaterListenerErrorCannotReplaceARefusedInterrupt() throws Exception {
        AssertionError first = new AssertionError("interrupt");
        Error second = new Error("settlement");
        var task = new FailurePreservingFuture<Void>() {
            @Override
            protected void interruptTask() {
                throw first;
            }

            @Override
            protected String pendingToString() {
                return "test";
            }
        };
        var observedBeforeListenerFailure = new AtomicReference<Boolean>();
        try (var log = new FailureLog(FailurePreservingFuture.class)) {
            var thrown = whileLocked(first, () -> {
                var recovery = new CancellationTarget.Recovery();
                task.addListener(
                        () -> {
                            observedBeforeListenerFailure.set(recovery.failed);
                            throw second;
                        },
                        Runnable::run);
                return assertThrows(
                        AssertionError.class, () -> task.observeCancellation(recovery, () -> task.cancel(true)));
            });
            assertThat(thrown).isSameAs(first);
            assertThat(observedBeforeListenerFailure).hasValue(true);
            assertThat(first.getSuppressed()).isEmpty();
            assertThat(task.isCancelled()).isTrue();
            assertThat(log.messages()).containsExactly(settlement(second));
        }
        assertThat(task.cancel(true)).isFalse();
    }

    @Test
    void onlyTheWinningCompletionPublishesItsValue() throws Exception {
        FailurePreservingFuture<Integer> future = new FailurePreservingFuture<Integer>() {
            @Override
            protected String pendingToString() {
                return "pending";
            }
        };
        ListenableFuture<TaskExitObservation<Integer>> observation = TaskObservation.unattributed(
                        "value", CancellationToken.create(), future)
                .view();

        assertThat(future.isDone()).isFalse();
        assertThat(future.isCancelled()).isFalse();
        assertThat(observation.isDone()).isFalse();
        assertThat(future.set(17)).isTrue();
        assertThat(future.set(42)).isFalse();
        assertThat(future.setException(new IllegalStateException())).isFalse();
        assertThat(future.isDone()).isTrue();
        assertThat(observation.isDone()).isTrue();
        assertThat(future.get(1, TimeUnit.SECONDS)).isEqualTo(17);
        assertThat(verifyNotNull(observation.get(1, TimeUnit.SECONDS)).result()).isEqualTo(17);
    }

    @Test
    void aReturnedThrowableIsStillAValue() throws Exception {
        IllegalArgumentException value = new IllegalArgumentException();
        ExecutionPhaseHintFuture<Throwable> task = ExecutionPhaseHintFuture.create(() -> value);
        ListenableFuture<?> signal = task.outcomeSignal();
        task.run();

        assertThat(task.get(1, TimeUnit.SECONDS)).isSameAs(value);
        assertThat(FailurePreservingFuture.settledResult(task).valueOrThrow()).isSameAs(value);
        assertThat(signal.get(1, TimeUnit.SECONDS)).isNull();
        assertThat(task.isCancelled()).isFalse();
    }

    @Test
    void aFailedTaskCancelsOnlyItsSignalAndKeepsTheCause() {
        CancellationException original = new CancellationException("application failure");
        ExecutionPhaseHintFuture<Integer> task = ExecutionPhaseHintFuture.create(() -> {
            throw original;
        });
        AtomicReference<ImmediateResult<Integer>> seen = new AtomicReference<>();
        task.addListener(() -> seen.set(FailurePreservingFuture.settledResult(task)), directExecutor());
        ListenableFuture<?> signal = task.outcomeSignal();
        task.run();

        assertThat(signal.isCancelled()).isTrue();
        assertThat(task.isCancelled()).isFalse();
        ImmediateResult<Integer> observed = verifyNotNull(seen.get());
        assertThat(observed.throwable()).isSameAs(original);
        assertThat(verifyNotNull(observed.failureCause()).kind()).isEqualTo(FailureCause.Kind.USER_CODE_FAILURE);
        assertThatThrownBy(task::get).isInstanceOf(ExecutionException.class).hasCauseReference(original);
        assertThatThrownBy(() -> task.get(1, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseReference(original);
        assertThat(task.cancel(true)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancellingAPendingSignalPreventsTaskEntry(boolean interrupt) {
        AtomicInteger calls = new AtomicInteger();
        ExecutionPhaseHintFuture<Integer> task = ExecutionPhaseHintFuture.create(calls::incrementAndGet);
        ListenableFuture<?> signal = task.outcomeSignal();
        ListenableFuture<?> second = task.outcomeSignal();

        assertThat(signal.cancel(interrupt)).isTrue();
        task.run();

        assertThat(calls).hasValue(0);
        assertThat(task.isCancelled()).isTrue();
        assertThat(task.wasInterrupted()).isEqualTo(interrupt);
        assertThat(second.isCancelled()).isTrue();
        assertThat(task.callableReleased()).isTrue();
        assertThatThrownBy(task::get).isInstanceOf(CancellationException.class);
    }
}
