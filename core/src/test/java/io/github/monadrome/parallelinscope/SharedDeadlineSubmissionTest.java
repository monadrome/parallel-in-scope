package io.github.monadrome.parallelinscope;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.ABORTED_BY_FAIL_FAST;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.DEADLINE_EXCEEDED;
import static io.github.monadrome.parallelinscope.SettleSignallingExecutor.await;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

final class SharedDeadlineSubmissionTest {
    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void aLateRequestReleasesTheHandoffWithoutChangingCompletedElements(JoinPolicy policy) throws Exception {
        var request = SettableFuture.<Void>create();
        var first = new CompletableFuture<Runnable>();
        var refillBlocked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var worker = Executors.newSingleThreadExecutor();
        try (var fixture = new BatchCombineFixture()) {
            fixture.mapper.action = command -> {
                if (!first.complete(command)) {
                    command.run();
                    refillBlocked.countDown();
                    await(release);
                }
            };
            var batch = fixture.map.submitBatch(
                    List.of(1, 2),
                    i -> i,
                    BatchOptions.timeout("completed", BatchCombineFixture.LIMIT)
                            .parallelism(1)
                            .joinPolicy(policy)
                            .cancelOn(request));
            var handingOff = worker.submit(first.get(5, SECONDS));
            try {
                await(refillBlocked);
                assertThat(batch.results()).allSatisfy(task -> assertThat(task).isDone());
                assertThat(batch.submitCanceller()).isNotDone();
                request.set(null);
                assertThat(batch.submitCanceller()).isCancelled();
                assertThat(batch.finish().valuesOrThrow()).containsExactly(1, 2);
                assertThat(handingOff.isDone()).isFalse();
                assertThat(fixture.clock.pendingHandles()).isZero();
            } finally {
                release.countDown();
                handingOff.get(5, SECONDS);
            }
        } finally {
            worker.shutdownNow();
            assertThat(worker.awaitTermination(5, SECONDS)).isTrue();
        }
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void closeAndParentCancellationOnlyDrainTheCompletedChildSubmission(JoinPolicy policy) throws Exception {
        for (boolean close : List.of(true, false)) {
            var parent = CancellationToken.create();
            var child = new CancellationToken(parent);
            var independent = new CancellationToken(child);
            var member = SettableFuture.<Integer>create();
            var submission = new SettlementPromise();
            var clock = new ManualClock();
            var batch = PreparedStates.batchOver(child, List.of(member), Duration.ZERO, submission);
            var nested = PreparedStates.bindSingleton(independent, Futures.immediateVoidFuture(), clock.scheduler());
            var all = ScopeJoin.bind(child, List.of(member), submission, clock.scheduler(), policy);
            var decisions = new java.util.ArrayList<CancellationToken.State>();
            child.addStateListener(decisions::add);

            member.set(42);
            assertThat(child.state()).isEqualTo(CancellationToken.State.COMPLETED);
            assertThat(submission).isNotDone();
            if (close) {
                batch.close();
            } else {
                parent.cancel();
            }
            assertThat(submission.wasInterrupted()).isTrue();
            assertThat(all).isCancelled();
            assertThat(parent.linkedChildCount()).isZero();
            assertThat(decisions).containsExactly(CancellationToken.State.COMPLETED);
            assertThat(batch.finish().valuesOrThrow()).containsExactly(42);
            assertThat(nested).isNotDone();
            nested.set(null);
        }
    }

    @Test
    void awaitAllSkipsTheCombineAndReleasesSubmissionWhileTheLastRefillIsBlocked() throws Exception {
        var failure = new IllegalStateException("first mapper");
        var first = new CompletableFuture<Runnable>();
        var refillBlocked = new CountDownLatch(1);
        var releaseRefill = new CountDownLatch(1);
        var threads = Executors.newFixedThreadPool(2);
        try (var fixture = new BatchCombineFixture()) {
            fixture.mapper.action = command -> {
                if (first.complete(command)) {
                    return;
                }
                command.run();
                refillBlocked.countDown();
                await(releaseRefill);
            };
            var run = threads.submit(() -> fixture.map
                    .batch("combined", BatchCombineFixture.LIMIT)
                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                    .parallelism(1)
                    .map(List.of(1, 2), i -> {
                        if (i == 1) {
                            throw failure;
                        }
                        return i;
                    })
                    .combine(fixture.combine, values -> values.size())
                    .runAll());

            // Let the caller leave the initial window so only the worker can take the refill.
            var command = first.get(5, SECONDS);
            Awaitility.await()
                    .pollDelay(Duration.ZERO)
                    .until(() -> fixture.runtime.snapshot().activeAdmissions() == 0);
            var worker = threads.submit(command);
            await(refillBlocked);
            var result = run.get(5, SECONDS);
            assertThat(worker.isDone()).isFalse();
            var elements = result.batchResult().results();
            TerminationAssertions.assertUserFailure(elements.get(0).termination());
            assertThat(elements.get(0).throwable()).isSameAs(failure);
            assertThat(elements.get(1).valueOrThrow()).isEqualTo(2);
            TerminationAssertions.assertCancelled(result.terminalResult().termination(), ABORTED_BY_FAIL_FAST);
            assertThat(fixture.combiner.commands).isEmpty();
            assertThat(result.termination().failure()).isSameAs(failure);
            assertThatThrownBy(result::terminalValueOrThrow).isSameAs(failure);

            releaseRefill.countDown();
            worker.get(5, SECONDS);
            fixture.runtime.close();
            assertThat(fixture.runtime.awaitQuiescence(Duration.ofSeconds(5))).isTrue();
        } finally {
            releaseRefill.countDown();
            threads.shutdown();
            assertThat(threads.awaitTermination(5, SECONDS)).isTrue();
        }
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void nestedCheckpointLeavesTheTimerResponsibleForABlockedRefill(JoinPolicy policy) throws Exception {
        var clock = new ManualClock();
        var budget = Duration.ofSeconds(1);
        var finishFirst = new CountDownLatch(1);
        var refillBlocked = new CountDownLatch(1);
        var releaseRefill = new CountDownLatch(1);
        var refillReturned = new CountDownLatch(1);
        var workers = new ThreadPoolExecutor(2, 2, 0, SECONDS, new LinkedBlockingQueue<>()) {
            private final AtomicInteger handoffs = new AtomicInteger();

            @Override
            public void execute(Runnable command) {
                if (handoffs.incrementAndGet() == 3) {
                    command.run();
                    refillBlocked.countDown();
                    try {
                        await(releaseRefill);
                    } finally {
                        refillReturned.countDown();
                    }
                } else {
                    super.execute(command);
                }
            }
        };
        var outer = new SettleSignallingExecutor(workers, 2);
        var inner = MoreExecutors.newDirectExecutorService();
        var caller = Executors.newSingleThreadExecutor();
        var outerId = ParId.of("outer");
        var innerId = ParId.of("inner");
        try (var runtime = ParRuntime.builder()
                .ticker(clock.ticker())
                .timeoutScheduler(clock.scheduler())
                .register(outerId, outer)
                .register(innerId, inner)
                .build()) {
            var nested = new CompletableFuture<TaskBatchResult<Integer>>();
            var run = caller.submit(() -> runtime.par(outerId)
                    .batch("outer", budget)
                    .joinPolicy(policy)
                    .parallelism(2)
                    .map(List.of(1, 2, 3), i -> {
                        if (i == 1) {
                            await(finishFirst);
                        } else if (i == 2) {
                            outer.markCurrentRun();
                            await(refillBlocked);
                            nested.complete(runtime.par(innerId)
                                    .batchInheriting("inner")
                                    .map(List.of(2), j -> {
                                        clock.advanceWithoutFiring(budget);
                                        Checkpoints.checkpoint();
                                        return j;
                                    })
                                    .runAll());
                            Checkpoints.checkpoint();
                        }
                        return i;
                    })
                    .runAll());

            // Only the initial admission can be open. Let its caller leave the submission loop
            // before the first completion takes the refill, so execute() stalls a worker.
            await(outer.handedOff());
            Awaitility.await()
                    .pollDelay(Duration.ZERO)
                    .until(() -> runtime.snapshot().activeAdmissions() == 0);
            finishFirst.countDown();
            await(outer.markedRunReturned());
            assertThat(nested.get(5, SECONDS).termination().cancellationReason())
                    .extracting(CancellationReason::kind)
                    .isEqualTo(DEADLINE_EXCEEDED);
            assertThat(clock.pendingHandles()).isOne();
            assertThat(run.isDone()).isFalse();

            clock.advance(Duration.ZERO);
            var results = run.get(5, SECONDS).results();
            assertThat(refillReturned.getCount()).isOne();
            assertThat(results.get(0).valueOrThrow()).isEqualTo(1);
            assertThat(results.get(1).cancellationReason())
                    .extracting(CancellationReason::kind)
                    .isEqualTo(DEADLINE_EXCEEDED);
            assertThat(results.get(2).valueOrThrow()).isEqualTo(3);
        } finally {
            finishFirst.countDown();
            releaseRefill.countDown();
            caller.shutdown();
            outer.shutdown();
            inner.shutdown();
            assertThat(outer.awaitTermination(5, SECONDS)).isTrue();
            assertThat(caller.awaitTermination(5, SECONDS)).isTrue();
        }
    }
}
