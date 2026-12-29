package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_CALLER;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_MEMBER;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.DEADLINE_EXCEEDED;
import static io.github.monadrome.parallelinscope.TerminationAssertions.assertCancelled;
import static io.github.monadrome.parallelinscope.TerminationAssertions.assertScopeCancelled;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mockStatic;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class GroupRecoveryDeliveryTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedHandoffDeliversAnAlreadyConfirmedTimeoutBeforeInterruptingTheWorker(boolean tighter) throws Exception {
        var budget = tighter ? Duration.ofSeconds(1) : BatchCombineFixture.LIMIT;
        var options = tighter ? TaskOptions.timeout(budget) : TaskOptions.inheritTimeout();
        var worker = Executors.newSingleThreadExecutor();
        var confirmed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var events = new ConcurrentLinkedQueue<String>();
        var failure = new AssertionError("rejection listener");
        try (var fixture = new BatchCombineFixture()) {
            fixture.mapper.action = worker::execute;
            fixture.combiner.action = command -> {
                // A plain rejection settles the member. An escaping listener fails admission.
                ((ListenableFuture<?>) command)
                        .addListener(
                                () -> {
                                    throw failure;
                                },
                                Runnable::run);
                assertThat(Uninterruptibles.awaitUninterruptibly(confirmed, 5, SECONDS))
                        .isTrue();
                throw new RejectedExecutionException("second handoff");
            };
            var group = fixture.runtime
                    .group("rollback", BatchCombineFixture.LIMIT)
                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                    .closeGrace(Duration.ofSeconds(2))
                    .par(TaskKey.named("running"), fixture.map, options, () -> {
                        try (var ignored = Checkpoints.onCancellation(() -> events.add("abort"))) {
                            fixture.clock.advanceWithoutFiring(budget);
                            var timeout = assertThrows(CancellationException.class, Checkpoints::checkpoint);
                            confirmed.countDown();
                            assertThrows(InterruptedException.class, () -> release.await(10, SECONDS));
                            events.add("interrupted");
                            throw timeout;
                        }
                    })
                    .par(TaskKey.named("rejected"), fixture.combine, () -> 1);

            assertThatThrownBy(group::runAll).isSameAs(failure);
            fixture.runtime.close();
            assertThat(fixture.runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
            assertThat(events).containsExactly("abort", "interrupted");
            assertThat(fixture.clock.pendingHandles()).isZero();
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }

    @Test
    void losingDirectCancellationPreservesTheGroupTimeoutForNestedWork() throws Exception {
        var source = SettableFuture.<String>create();
        var nested = new CompletableFuture<ScopeTermination>();
        try (var fixture = new GroupScheduleFixture()) {
            var result = fixture.runtime
                    .group("outer", GroupScheduleFixture.LIMIT)
                    .adopt(GroupScheduleFixture.SOURCE, source)
                    .par(GroupScheduleFixture.FIRST, fixture.queued, () -> {
                        fixture.clock.advanceWithoutFiring(GroupScheduleFixture.LIMIT);
                        Checkpoints.checkpoint();
                        throw new AssertionError("deadline was not confirmed");
                    })
                    .par(GroupScheduleFixture.SECOND, fixture.direct, () -> {
                        cancelAcrossCheckpoint(source, fixture.commands.get(0));
                        nested.complete(fixture.runtime
                                .group("nested", GroupScheduleFixture.LIMIT)
                                .adopt(TaskKey.named("pending"), SettableFuture.create())
                                .runAll()
                                .termination());
                        Checkpoints.checkpoint();
                        throw new AssertionError("missing cancellation");
                    })
                    .runAll();

            assertScopeCancelled(result.termination(), CANCELLED_BY_MEMBER);
            assertCancelled(result.resultOf(GroupScheduleFixture.SOURCE).termination(), CANCELLED_BY_CALLER);
            assertCancelled(result.resultOf(GroupScheduleFixture.FIRST).termination(), DEADLINE_EXCEEDED);
            assertCancelled(result.resultOf(GroupScheduleFixture.SECOND).termination(), DEADLINE_EXCEEDED);
            assertScopeCancelled(nested.get(2, SECONDS), DEADLINE_EXCEEDED);
            fixture.clock.advance(Duration.ZERO);
            assertThat(fixture.clock.pendingHandles()).isZero();
        }
    }

    /** Run a queued sibling after the real attribution read and before the direct canceller can commit. */
    private static void cancelAcrossCheckpoint(SettableFuture<String> source, Runnable sibling) {
        var group = verifyNotNull(TaskExecutionContext.current())
                .multiTaskContext()
                .cancellationToken()
                .cancellationParent();
        try (var ignored = mockStatic(TokenOutcomes.class, call -> {
            Object reason = call.callRealMethod();
            if (reason instanceof CancellationReason
                    && call.getArgument(0) == group
                    && GroupScheduleFixture.SOURCE.name().equals(call.getArgument(1))) {
                sibling.run();
            }
            return reason;
        })) {
            assertThat(source.cancel(true)).isTrue();
        }
    }
}
