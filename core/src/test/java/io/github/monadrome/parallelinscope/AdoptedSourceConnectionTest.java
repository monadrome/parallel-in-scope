package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.util.concurrent.AbstractFuture;
import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Listener handoff after binding has a member outcome and an independent source lifetime. */
class AdoptedSourceConnectionTest {
    private static final ParId WORKER = ParId.of("worker");
    private static final TaskKey<String> SOURCE = TaskKey.named("source");
    private static final TaskKey<Integer> SIBLING = TaskKey.named("sibling");
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private final ExecutorService executor = MoreExecutors.newDirectExecutorService();
    private final ParRuntime runtime =
            ParRuntime.builder().register(WORKER, executor).build();

    private final FailureLog warnings = new FailureLog(AdoptedSource.class);

    @AfterEach
    void tearDown() {
        warnings.close();
        runtime.close();
        executor.shutdownNow();
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void refusedHandoffFailsOnlyThisMemberUntilThePolicyDecides(JoinPolicy policy) throws Exception {
        RefusingSource source = new RefusingSource();
        AssertionError cancellationFailure = new AssertionError("listener failed during cancellation");
        source.failDuringCancellation(cancellationFailure);
        AtomicInteger calls = new AtomicInteger();

        TaskGroupResult<Void> result = runtime.group("refused", TIMEOUT)
                .joinPolicy(policy)
                .adopt(SOURCE, source)
                .par(SIBLING, runtime.par(WORKER), calls::incrementAndGet)
                .runAll();

        TerminationAssertions.assertScopeFailed(result.termination(), FailureCause.Kind.SUBMISSION_REJECTED);
        TerminationAssertions.assertSubmissionFailure(result.resultOf(SOURCE).termination());
        assertThat(result.resultOf(SOURCE).throwable()).hasCauseReference(source.refusal);
        assertThat(source.isCancelled()).isTrue();
        assertThat(source.interrupted).isTrue();
        assertThat(source.cancellations).hasValue(1);
        assertThat(warnings.records()).extracting(LogRecord::getLevel).containsExactly(Level.WARNING);
        assertThat(warnings.messages())
                .containsExactly("a listener of adopted member 'source' failed while the group cancelled it with "
                        + cancellationFailure.getClass().getName());
        if (policy == JoinPolicy.AWAIT_ALL) {
            assertThat(calls).hasValue(1);
            assertThat(result.resultOf(SIBLING).valueOrThrow()).isEqualTo(1);
        } else {
            assertThat(calls).hasValue(0);
            TerminationAssertions.assertCancelled(
                    result.resultOf(SIBLING).termination(), CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
        }
        assertThat(result.executionExitConfirmed()).isTrue();
        runtime.close();
        assertThat(runtime.awaitQuiescence(TIMEOUT)).isTrue();
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void anEarlierCancellationSurvivesRefusalAndReleasesTheAlreadySettledSource(JoinPolicy policy) throws Exception {
        RefusingSource source = new RefusingSource();
        TaskGroupResult<Void> result = runtime.group("cancelled", TIMEOUT)
                .joinPolicy(policy)
                .cancelOn(Futures.immediateVoidFuture())
                .adopt(SOURCE, source)
                .runAll();

        TerminationAssertions.assertScopeCancelled(result.termination(), CancellationReason.Kind.CANCELLED_BY_CALLER);
        assertThat(source.cancellations).hasValue(1);
        assertThat(warnings.records()).extracting(LogRecord::getLevel).containsExactly(Level.WARNING);
        assertThat(warnings.messages())
                .containsExactly("listener registration for adopted member 'source' failed after completion with "
                        + source.refusal.getClass().getName());
        assertThat(source.isCancelled()).isTrue();
        assertThat(source.interrupted).isTrue();
        assertThat(result.executionExitConfirmed()).isTrue();
        runtime.close();
        assertThat(runtime.awaitQuiescence(TIMEOUT)).isTrue();
    }

    @Test
    void anInlineResultWinsWhenRegistrationThenThrows() throws Exception {
        AtomicInteger cancellations = new AtomicInteger();
        AbstractFuture<String> source = new AbstractFuture<String>() {
            @Override
            public void addListener(Runnable listener, Executor executor) {
                super.addListener(listener, executor);
                set("accepted");
                throw new AssertionError("after delivery");
            }

            @Override
            public boolean cancel(boolean interrupt) {
                cancellations.incrementAndGet();
                return super.cancel(interrupt);
            }
        };

        TaskGroupResult<Void> result =
                runtime.group("inline", TIMEOUT).adopt(SOURCE, source).runAll();

        TerminationAssertions.assertScopeSucceeded(result.termination());
        assertThat(result.resultOf(SOURCE).valueOrThrow()).isEqualTo("accepted");
        assertThat(cancellations).hasValue(0);
        assertThat(result.executionExitConfirmed()).isTrue();
        runtime.close();
        assertThat(runtime.awaitQuiescence(TIMEOUT)).isTrue();
    }

    @Test
    void registrationCanFailWhileTheFinishedSourceIsStillDeliveringItsValue() throws Exception {
        SettableFuture<String> finished = SettableFuture.create();
        CountDownLatch registered = new CountDownLatch(1);
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        IllegalStateException refusal = new IllegalStateException("registration refused during delivery");
        ListenableFuture<String> source = new SimpleForwardingListenableFuture<String>(finished) {
            @Override
            public void addListener(Runnable listener, Executor executor) {
                super.addListener(listener, executor);
                registered.countDown();
                if (!Uninterruptibles.awaitUninterruptibly(reading, 5, TimeUnit.SECONDS)) {
                    throw new AssertionError("the callback never began reading the value");
                }
                throw refusal;
            }

            @Override
            public @Nullable String get() throws InterruptedException, ExecutionException {
                reading.countDown();
                if (!release.await(10, TimeUnit.SECONDS)) {
                    throw new AssertionError("the group waited for delivery after rejecting the member");
                }
                return super.get();
            }
        };

        ExecutorService producer = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> delivery =
                    producer.submit(() -> registered.await(5, TimeUnit.SECONDS) && finished.set("late delivery"));
            TaskGroupResult<Void> result = runtime.group("delivery", TIMEOUT)
                    .closeGrace(Duration.ZERO)
                    .adopt(SOURCE, source)
                    .runAll();

            assertThat(finished.isDone()).isTrue();
            assertThat(delivery.isDone()).isFalse();
            assertThat(result.executionExitConfirmed()).isTrue();
            TerminationAssertions.assertSubmissionFailure(
                    result.resultOf(SOURCE).termination());
            assertThat(result.resultOf(SOURCE).throwable()).hasCauseReference(refusal);
            release.countDown();
            assertThat(delivery.get(5, TimeUnit.SECONDS)).isTrue();
            assertThat(result.resultOf(SOURCE).throwable()).hasCauseReference(refusal);
            runtime.close();
            assertThat(runtime.awaitQuiescence(TIMEOUT)).isTrue();
        } finally {
            release.countDown();
            producer.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void refusingCancellationKeepsTheSlotUntilALaterExitNotification(boolean retainedThenThrew) throws Exception {
        PendingSource source = new PendingSource() {
            @Override
            void observeExit(Runnable listener, Executor executor) {
                super.observeExit(listener, executor);
                if (retainedThenThrew) {
                    throw refusal;
                }
            }
        };
        TaskGroupResult<Void> result = runtime.group("pending", TIMEOUT)
                .closeGrace(Duration.ZERO)
                .adopt(SOURCE, source)
                .runAll();

        TerminationAssertions.assertSubmissionFailure(result.resultOf(SOURCE).termination());
        assertThat(result.resultOf(SOURCE).throwable()).hasCauseReference(source.refusal);
        assertThat(source.cancelRequests).hasValue(1);
        assertThat(source.registrations).hasValue(2);
        if (retainedThenThrew) {
            assertThat(warnings.records()).extracting(LogRecord::getLevel).containsExactly(Level.WARNING);
            assertThat(warnings.messages())
                    .containsExactly("could not register an exit listener for adopted member 'source' with "
                            + source.refusal.getClass().getName());
        } else {
            assertThat(warnings.records()).isEmpty();
        }
        assertThat(result.executionExitConfirmed()).isFalse();
        assertThat(result.unexitedExecutions()).containsEntry("source", 1);
        runtime.close();
        assertThat(runtime.awaitQuiescence(Duration.ZERO)).isFalse();
        assertThat(source.complete()).isTrue();
        assertThat(runtime.awaitQuiescence(TIMEOUT)).isTrue();
        assertThat(source.valueReads).hasValue(0);
        assertThat(result.executionExitConfirmed()).isFalse();
        TerminationAssertions.assertSubmissionFailure(result.resultOf(SOURCE).termination());
    }

    @Test
    void settlementDuringARejectedExitRegistrationStillDrainsTheSlot() throws Exception {
        PendingSource source = new PendingSource() {
            @Override
            void observeExit(Runnable listener, Executor executor) {
                complete();
                throw new IllegalStateException("exit observer refused");
            }
        };
        TaskGroupResult<Void> result = runtime.group("just-finished", TIMEOUT)
                .closeGrace(Duration.ZERO)
                .adopt(SOURCE, source)
                .runAll();
        TerminationAssertions.assertSubmissionFailure(result.resultOf(SOURCE).termination());
        assertThat(result.resultOf(SOURCE).throwable()).hasCauseReference(source.refusal);
        assertThat(source.isDone()).isTrue();
        assertThat(result.executionExitConfirmed()).isTrue();
        runtime.close();
        assertThat(runtime.awaitQuiescence(TIMEOUT)).isTrue();
    }

    /** Rejects even a callback attached after cancellation. */
    private static final class RefusingSource extends AbstractFuture<String> {
        final IllegalStateException refusal = new IllegalStateException("listener refused");
        final AtomicInteger cancellations = new AtomicInteger();
        volatile boolean interrupted;

        void failDuringCancellation(AssertionError failure) {
            super.addListener(
                    () -> {
                        throw failure;
                    },
                    MoreExecutors.directExecutor());
        }

        @Override
        public void addListener(Runnable listener, Executor executor) {
            throw refusal;
        }

        @Override
        public boolean cancel(boolean interrupt) {
            cancellations.incrementAndGet();
            interrupted = interrupt;
            return super.cancel(interrupt);
        }
    }

    /** Declines cancellation and exposes a second opportunity to observe actual settlement. */
    private static class PendingSource extends AbstractFuture<String> {
        final AssertionError refusal = new AssertionError("listener refused");
        final AtomicInteger cancelRequests = new AtomicInteger();
        final AtomicInteger registrations = new AtomicInteger();
        final AtomicInteger valueReads = new AtomicInteger();

        @Override
        public @Nullable String get() throws InterruptedException, ExecutionException {
            valueReads.incrementAndGet();
            return super.get();
        }

        @Override
        public void addListener(Runnable listener, Executor executor) {
            if (registrations.incrementAndGet() == 1) {
                throw refusal;
            }
            observeExit(listener, executor);
        }

        void observeExit(Runnable listener, Executor executor) {
            super.addListener(listener, executor);
        }

        @Override
        public boolean cancel(boolean interrupt) {
            cancelRequests.incrementAndGet();
            return false;
        }

        boolean complete() {
            return set("late");
        }
    }
}
