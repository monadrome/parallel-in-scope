package io.github.monadrome.parallelinscope;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_CALLER;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.DEADLINE_EXCEEDED;
import static io.github.monadrome.parallelinscope.TerminationAssertions.assertCancelled;
import static io.github.monadrome.parallelinscope.TerminationAssertions.assertScopeCancelled;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class InlineDeadlineDeliveryTest {
    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void outerRequestAbortsTheTimedOutInlineMapperBeforeInterruptingIt(JoinPolicy policy) throws Exception {
        var caller = Executors.newSingleThreadExecutor();
        var request = SettableFuture.<Void>create();
        var ready = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var delivered = new CountDownLatch(1);
        var events = new ConcurrentLinkedQueue<String>();
        var nested = new CompletableFuture<TaskBatchResult<Integer>>();
        var shorter = Duration.ofSeconds(1);
        try (var fixture = new BatchCombineFixture()) {
            var run = caller.submit(() -> fixture.map
                    .batch("outer", BatchCombineFixture.LIMIT)
                    .cancelOn(request)
                    .joinPolicy(policy)
                    .map(List.of(1), value -> {
                        Thread runner = Thread.currentThread();
                        nested.complete(fixture.combine
                                .batch("inner", shorter)
                                .joinPolicy(policy)
                                .<Integer, Integer>map(List.of(value), item -> {
                                    assertThat(Thread.currentThread()).isSameAs(runner);
                                    try (var ignored = Checkpoints.onCancellation(() -> events.add("abort"))) {
                                        fixture.clock.advanceWithoutFiring(shorter);
                                        var signal = assertThrows(CancellationException.class, Checkpoints::checkpoint);
                                        ready.countDown();
                                        assertThrows(InterruptedException.class, () -> release.await(10, SECONDS));
                                        events.add("interrupted");
                                        throw signal;
                                    }
                                })
                                .runAll());
                        // The inner interrupt can wake this mapper before cancellation reaches
                        // its own future. Hold the return so a legitimate success cannot win.
                        assertThat(Uninterruptibles.awaitUninterruptibly(delivered, 10, SECONDS))
                                .isTrue();
                        return value;
                    })
                    .runAll());

            assertThat(ready.await(5, SECONDS)).isTrue();
            assertThat(fixture.clock.pendingHandles()).isEqualTo(2);
            assertThat(events).isEmpty();
            assertThat(request.set(null)).isTrue();
            delivered.countDown();

            // Let the interrupt close the registration before the delayed alarm can cover a missed abort.
            var outer = run.get(5, SECONDS);
            var inner = nested.get(5, SECONDS);
            assertScopeCancelled(outer.termination(), CANCELLED_BY_CALLER);
            assertCancelled(outer.results().get(0).termination(), CANCELLED_BY_PARENT_SCOPE);
            assertScopeCancelled(inner.termination(), DEADLINE_EXCEEDED);
            assertCancelled(inner.results().get(0).termination(), DEADLINE_EXCEEDED);
            assertThat(events).containsExactly("abort", "interrupted");

            fixture.clock.advance(Duration.ZERO);
            assertThat(events).containsExactly("abort", "interrupted");
            assertThat(fixture.clock.pendingHandles()).isZero();
        } finally {
            delivered.countDown();
            release.countDown();
            caller.shutdownNow();
        }
    }
}
