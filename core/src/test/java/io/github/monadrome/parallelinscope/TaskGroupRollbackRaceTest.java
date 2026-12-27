package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.PreparedStates.AbortingMember;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Separate explicit rollback of a member timer from its ordinary completion listener. */
@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TaskGroupRollbackRaceTest {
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
