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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void enclosingGetCannotInterruptAnInlineResourceBeforeItsAbort(JoinPolicy policy) throws Exception {
        var caller = Executors.newSingleThreadExecutor();
        var request = SettableFuture.<Void>create();
        var ready = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        var stop = new CountDownLatch(1);
        var events = new ConcurrentLinkedQueue<String>();
        var shorter = Duration.ofSeconds(1);
        try (var fixture = new BatchCombineFixture()) {
            var run = caller.submit(() -> fixture.map
                    .batch("outer", BatchCombineFixture.LIMIT)
                    .cancelOn(request)
                    .joinPolicy(policy)
                    .map(List.of(1), value -> {
                        FutureTask<Integer> inline =
                                new FutureTask<>(() -> {
                                    // This listener is behind the wait window but ahead of the child.
                                    // Let the worker close its registration before the next listener runs.
                                    currentToken().addStateListener(state -> {
                                        if (!Uninterruptibles.awaitUninterruptibly(closed, 5, SECONDS)) {
                                            events.add("window did not interrupt");
                                        }
                                    });
                                    var child = fixture.combine
                                            .batch("inner", shorter)
                                            .joinPolicy(policy)
                                            .map(List.of(value), item -> {
                                                try (var ignored =
                                                        Checkpoints.onCancellation(() -> events.add("abort"))) {
                                                    fixture.clock.advanceWithoutFiring(shorter);
                                                    var signal = assertThrows(
                                                            CancellationException.class, Checkpoints::checkpoint);
                                                    ready.countDown();
                                                    assertThrows(
                                                            InterruptedException.class, () -> stop.await(10, SECONDS));
                                                    events.add("interrupt");
                                                    throw signal;
                                                } finally {
                                                    closed.countDown();
                                                }
                                            })
                                            .runAll();
                                    assertScopeCancelled(child.termination(), DEADLINE_EXCEEDED);
                                    return value;
                                }) {
                                    @Override
                                    public Integer get(long timeout, TimeUnit unit)
                                            throws InterruptedException, ExecutionException, TimeoutException {
                                        run();
                                        return super.get(timeout, unit);
                                    }
                                };
                        try {
                            return Checkpoints.checkGet(inline);
                        } catch (ExecutionException error) {
                            throw new AssertionError(error);
                        }
                    })
                    .runAll());
            assertThat(ready.await(5, SECONDS)).isTrue();
            assertThat(request.set(null)).isTrue();
            assertThat(closed.await(3, SECONDS)).isTrue();
            assertThat(run.get(5, SECONDS)).isNotNull();
            assertThat(events).containsExactly("abort", "interrupt");
            assertThat(fixture.clock.pendingHandles()).isZero();
        } finally {
            stop.countDown();
            caller.shutdownNow();
        }
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void rollbackReachesAnInlineRequestPausedAfterPublication(JoinPolicy policy) throws Exception {
        var workers = Executors.newFixedThreadPool(2);
        var request = SettableFuture.<Void>create();
        var committed = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var resumed = new CompletableFuture<Boolean>();
        var closed = new CountDownLatch(1);
        var events = new ConcurrentLinkedQueue<String>();
        var cause = new AssertionError("outer handoff");
        var notifications = new ConcurrentLinkedQueue<CancellationToken.State>();
        try (var fixture = new BatchCombineFixture();
                var ignored = PreparedStates.failBatchAssembly(committed, cause)) {
            fixture.mapper.action = workers::execute;
            var outer = fixture.map
                    .batch("outer", BatchCombineFixture.LIMIT)
                    .joinPolicy(policy)
                    .closeGrace(Duration.ZERO)
                    .map(
                            List.of(1),
                            item -> fixture.combine
                                    .batch("inner", Duration.ofSeconds(1))
                                    .joinPolicy(policy)
                                    .cancelOn(request)
                                    .map(List.of(item), value -> {
                                        var token = currentToken();
                                        token.addStateListener(notifications::add);
                                        TokenPublicationGate.pauseAfterCommit(
                                                CancellationToken.State.CANCELLED, token, committed, resume, resumed);
                                        try (var abort = Checkpoints.onCancellation(() -> events.add("abort"))) {
                                            workers.execute(() -> request.set(null));
                                            assertThrows(InterruptedException.class, () -> resume.await(10, SECONDS));
                                            events.add("interrupt");
                                            return value;
                                        } finally {
                                            closed.countDown();
                                        }
                                    })
                                    .runAll());
            assertThat(assertThrows(AssertionError.class, outer::runAll)).isSameAs(cause);
            assertThat(closed.await(5, SECONDS)).isTrue();
            assertThat(resumed.isDone()).isFalse();
            assertThat(events).containsExactly("abort", "interrupt");
            resume.countDown();
            assertThat(resumed.get(5, SECONDS)).isTrue();
            fixture.runtime.close();
            assertThat(fixture.runtime.awaitQuiescence(Duration.ofSeconds(5))).isTrue();
            assertThat(notifications).containsExactly(CancellationToken.State.CANCELLED);
            assertThat(events).containsExactly("abort", "interrupt");
            assertThat(fixture.clock.pendingHandles()).isZero();
        } finally {
            resume.countDown();
            workers.shutdownNow();
        }
    }

    private static CancellationToken currentToken() {
        return com.google.common.base.Verify.verifyNotNull(TaskExecutionContext.current())
                .multiTaskContext()
                .cancellationToken();
    }
}
