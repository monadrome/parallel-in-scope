package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.PreparedStates.AbortingMember;
import io.github.monadrome.parallelinscope.PreparedStates.PausedCancellation;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Separate explicit rollback of a member timer from its ordinary completion listener. */
@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TaskGroupRollbackRaceTest {
    @ParameterizedTest
    @CsvSource({"true, AWAIT_ALL", "true, FAIL_FAST", "false, AWAIT_ALL", "false, FAIL_FAST"})
    void rollbackReachesTheSecondAbortBeforeEitherWorkerIsInterrupted(boolean group, JoinPolicy policy)
            throws Exception {
        var workers = Executors.newFixedThreadPool(3);
        var submitting = new CountDownLatch(group ? 1 : 0);
        var failure = new AssertionError("handoff");
        try (var fixture = new BatchCombineFixture()) {
            var paused = new PausedCancellation(fixture.clock);
            fixture.mapper.action = workers::execute;
            Future<Boolean> delivery = workers.submit(() -> {
                if (!paused.ready.await(5, TimeUnit.SECONDS) || !submitting.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("two live workers and a failing handoff required");
                }
                return paused.request.set(null);
            });
            try {
                if (group) {
                    failGroupHandoff(fixture, paused, policy, submitting, failure);
                } else {
                    try (var ignored = PreparedStates.failBatchAssembly(paused.firstAbort, failure)) {
                        var batch = fixture.map
                                .batch("rollback", BatchCombineFixture.LIMIT)
                                .joinPolicy(policy)
                                .cancelOn(paused.request)
                                .closeGrace(Duration.ZERO)
                                .map(List.of(1, 2), value -> paused.execute());
                        assertThatThrownBy(batch::runAll).isSameAs(failure);
                    }
                }
                assertThat(paused.exited.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(delivery.isDone()).isFalse();
                assertThat(paused.events).containsExactly("abort", "abort", "interrupt", "interrupt");
                assertThat(paused.timersAtSecondAbort.getNow(-1)).isEqualTo(group ? 2 : 1);
                assertThat(fixture.clock.pendingHandles()).isZero();
                assertThat(fixture.runtime.inFlight()).isZero();
            } finally {
                paused.resume.countDown();
            }
            assertThat(delivery.get(3, TimeUnit.SECONDS)).isTrue();
            assertThat(paused.notices).hasValue(2);
            assertThat(paused.events).containsExactly("abort", "abort", "interrupt", "interrupt");
            fixture.runtime.close();
            assertThat(fixture.runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
        } finally {
            workers.shutdownNow();
        }
    }

    private static void failGroupHandoff(
            BatchCombineFixture fixture,
            PausedCancellation paused,
            JoinPolicy policy,
            CountDownLatch submitting,
            AssertionError failure) {
        fixture.combiner.action = command -> {
            ((ListenableFuture<?>) command)
                    .addListener(
                            () -> {
                                throw failure;
                            },
                            Runnable::run);
            submitting.countDown();
            if (!Uninterruptibles.awaitUninterruptibly(paused.firstAbort, 5, TimeUnit.SECONDS)) {
                throw new AssertionError("the broadcaster did not claim cancellation");
            }
            throw new RejectedExecutionException("last handoff");
        };
        var group = fixture.runtime
                .group("rollback", BatchCombineFixture.LIMIT)
                .joinPolicy(policy)
                .cancelOn(paused.request)
                .closeGrace(Duration.ZERO)
                .par(TaskKey.named("one"), fixture.map, TaskOptions.timeout(Duration.ofSeconds(5)), paused::execute)
                .par(TaskKey.named("two"), fixture.map, paused::execute)
                .par(TaskKey.named("reject"), fixture.combine, () -> 1);
        assertThatThrownBy(group::runAll).isSameAs(failure);
    }

    @Test
    void failedHandoffRetiresATighterDeadlineWhileParentCancellationIsInAnAbortHook() throws Exception {
        AbortingMember member = new AbortingMember();
        CountDownLatch submitting = new CountDownLatch(1);
        AssertionError handoff = new AssertionError("listener");
        ExecutorService rejecting = mock(ExecutorService.class);
        doAnswer(invocation -> {
                    ListenableFuture<?> task = invocation.getArgument(0);
                    task.addListener(
                            () -> {
                                throw handoff;
                            },
                            MoreExecutors.directExecutor());
                    submitting.countDown();
                    if (!member.aborting.await(6, TimeUnit.SECONDS)) {
                        throw new AssertionError("the first member did not enter its abort hook");
                    }
                    throw new RejectedExecutionException("rejection");
                })
                .when(rejecting)
                .execute(any());

        SettableFuture<Void> signal = SettableFuture.create();
        ExecutorService workers = Executors.newSingleThreadExecutor(member::worker);
        ExecutorService callers = Executors.newFixedThreadPool(2);
        ParId work = ParId.of("work");
        ParId reject = ParId.of("reject");
        try (ParRuntime runtime = ParRuntime.builder()
                .ticker(member.clock.ticker())
                .timeoutScheduler(member.clock.scheduler())
                .register(work, workers)
                .register(reject, rejecting)
                .build()) {
            CompletableFuture<Integer> active = new CompletableFuture<>();
            Future<?> outcome = callers.submit(() -> {
                try (AutoCloseable sample = PreparedStates.sampleAdmissionAtCleanup(runtime, active)) {
                    return runtime.group("startup", Duration.ofMinutes(1))
                            .joinPolicy(JoinPolicy.AWAIT_ALL)
                            .closeGrace(Duration.ofSeconds(1))
                            .cancelOn(signal)
                            .par(
                                    TaskKey.<String>named("held"),
                                    runtime.par(work),
                                    TaskOptions.timeout(Duration.ofSeconds(5)),
                                    member::execute)
                            .par(TaskKey.named("reject"), runtime.par(reject), () -> "ignored")
                            .runAll();
                }
            });
            assertThat(member.running.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(submitting.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(member.clock.pendingHandles()).isEqualTo(2);
            Future<Boolean> cancellation = callers.submit(() -> signal.set(null));
            try {
                assertThat(member.aborting.await(5, TimeUnit.SECONDS)).isTrue();
                // Only rollback can retire the tighter deadline before this interrupt.
                assertThat(member.timersAtInterrupt.get(5, TimeUnit.SECONDS)).isZero();
                assertThat(cancellation.isDone()).isFalse();
            } finally {
                member.release.countDown();
            }
            assertThatThrownBy(() -> outcome.get(5, TimeUnit.SECONDS)).hasCauseReference(handoff);
            assertThat(active.get(3, TimeUnit.SECONDS)).isZero();
            assertThat(cancellation.get(5, TimeUnit.SECONDS)).isTrue();
            runtime.close();
            assertThat(runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
        } finally {
            member.release.countDown();
            callers.shutdownNow();
            workers.shutdownNow();
        }
    }
}
