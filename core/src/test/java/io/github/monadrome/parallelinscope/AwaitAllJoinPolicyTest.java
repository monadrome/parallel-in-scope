package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@link JoinPolicy#AWAIT_ALL}: the scope's outcome is decided when every member has settled, while
 * deadline, {@code cancelOn}, and parent cancellation still cancel exactly as under fail-fast.
 *
 * <p>Invariants and the interleavings each test pins:
 *
 * <ul>
 *   <li>An {@code AWAIT_ALL} token commits {@code COMPLETED} exactly when every bound future has
 *       settled, whatever they settled as, and a member's failure or cancellation commits nothing.
 *   <li>A member cancelled directly and a sibling that fails afterwards keep their own
 *       terminations; the scope is {@code FAILED} by the first failure in declaration order.
 *   <li>A deadline that fires after a member failed cancels only the unfinished members; finished
 *       members keep their results and the recorded failure still names the scope.
 *   <li>A declared combine is cancelled, with a committed {@code ABORTED_BY_FAIL_FAST} reason, by
 *       the thread that settles the last member when any member did not succeed, before the
 *       convergence barrier can count it; convergence does not wait for a combine nothing would
 *       ever settle. The same holds for {@code mapAndCombine}.
 *   <li>An enclosing scope's cancellation still cancels an {@code AWAIT_ALL} child; a completed
 *       {@code AWAIT_ALL} token does not cancel its children.
 *   <li>The sliding window keeps refilling after an element fails.
 * </ul>
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@SuppressWarnings("NullAway.Init")
class AwaitAllJoinPolicyTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final TaskKey<String> M0 = TaskKey.named("m0");
    private static final TaskKey<String> M1 = TaskKey.named("m1");
    private static final Logger AGGREGATE_FUTURE =
            Logger.getLogger("com.google.common.util.concurrent.AggregateFuture");

    private ExecutorService pool;
    private ExecutorService innerPool;
    private ScheduledExecutorService timer;
    private ParRuntime runtime;

    @AfterEach
    void cleanUp() {
        if (runtime != null) {
            runtime.close();
        }
        for (ExecutorService executor : Arrays.asList(pool, innerPool, timer)) {
            if (executor != null) {
                executor.shutdownNow();
            }
        }
    }

    // ---- Use cases written against the API ----

    /** A multi-SKU quote: one SKU's failure must not cancel the others, and must stay a failure. */
    @Test
    void aBestEffortBatchRunsEveryElementAndReportsTheFailure() {
        SettleSignallingExecutor executor = signallingPool(4, 4);
        Par quotes = runtime.par(ParId.of("pool"));
        IllegalStateException pricingDown = new IllegalStateException("pricing down for sku-b");

        TaskBatchResult<String> result = quotes.map(
                Arrays.asList("sku-a", "sku-b", "sku-c", "sku-d"),
                sku -> {
                    if (sku.equals("sku-b")) {
                        executor.markCurrentRun();
                        throw pricingDown;
                    }
                    SettleSignallingExecutor.await(executor.markedRunReturned());
                    return "quote-" + sku;
                },
                BatchOptions.timeout("quotes", TIMEOUT).joinPolicy(JoinPolicy.AWAIT_ALL));

        assertThat(result.results()).hasSize(4);
        assertThat(result.results().get(0).termination().value()).isEqualTo("quote-sku-a");
        TerminationAssertions.assertUserFailure(result.results().get(1).termination());
        assertThat(result.results().get(1).failure()).isSameAs(pricingDown);
        assertThat(result.results().get(2).termination().value()).isEqualTo("quote-sku-c");
        assertThat(result.results().get(3).termination().value()).isEqualTo("quote-sku-d");
        assertThat(result.terminationKindCounts())
                .containsEntry(TaskTermination.Kind.SUCCESS, 3)
                .containsEntry(TaskTermination.Kind.FAILED, 1)
                .hasSize(2);
        TerminationAssertions.assertScopeFailed(result.termination(), FailureCause.Kind.USER_CODE_FAILURE);
        assertThat(result.termination().failure()).isSameAs(pricingDown);
        assertThatThrownBy(result::orThrow).isSameAs(pricingDown);
    }

    /** Shutting down every subsystem: one subsystem's failure must not skip the others' shutdown. */
    @Test
    void aShutdownGroupStopsEverySubsystemAndReportsEachOutcome() {
        SettleSignallingExecutor executor = signallingPool(3, 3);
        Par subsystems = runtime.par(ParId.of("pool"));
        TaskKey<String> cache = TaskKey.named("cache");
        TaskKey<String> database = TaskKey.named("database");
        TaskKey<String> queue = TaskKey.named("queue");
        TaskKey<String> summary = TaskKey.named("summary");
        IllegalStateException cacheStuck = new IllegalStateException("cache did not flush");
        AtomicBoolean summaryRan = new AtomicBoolean();

        TaskGroupResult<String> result = runtime.group("shutdown", TIMEOUT)
                .joinPolicy(JoinPolicy.AWAIT_ALL)
                .par(cache, subsystems, () -> {
                    executor.markCurrentRun();
                    throw cacheStuck;
                })
                .par(database, subsystems, () -> {
                    SettleSignallingExecutor.await(executor.markedRunReturned());
                    return "database closed";
                })
                .par(queue, subsystems, () -> {
                    SettleSignallingExecutor.await(executor.markedRunReturned());
                    return "queue drained";
                })
                .combine(summary, subsystems, values -> {
                    summaryRan.set(true);
                    return "all stopped";
                })
                .runAll();

        assertThat(result.results()).hasSize(3);
        TerminationAssertions.assertUserFailure(result.resultOf(cache).termination());
        assertThat(result.resultOf(database).termination().value()).isEqualTo("database closed");
        assertThat(result.resultOf(queue).termination().value()).isEqualTo("queue drained");
        TerminationAssertions.assertCancelled(
                verifyNotNull(result.terminalResult()).termination(), CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
        assertThat(summaryRan).isFalse();
        TerminationAssertions.assertScopeFailed(result.termination());
        assertThat(result.termination().failedTask()).isEqualTo("cache");
        assertThat(result.failedTaskName()).isEqualTo("cache");
        assertThatThrownBy(result::orThrow).isSameAs(cacheStuck);
        assertThat(result.executionExitConfirmed()).isTrue();
    }

    // ---- Token ----

    @Test
    void anAwaitAllTokenCompletesOnlyWhenEveryBoundFutureSettledAndNeverCommitsFailFast() {
        timer = Executors.newSingleThreadScheduledExecutor();
        CancellationToken token = new CancellationToken();
        List<SettableFuture<String>> futures = PreparedStates.bindAwaitingAll(token, 3, timer);

        futures.get(0).setException(new IllegalStateException("first"));
        futures.get(1).cancel(false);

        assertThat(token.state()).isEqualTo(CancellationToken.State.RUNNING);
        assertThat(futures.get(2).isCancelled()).isFalse();

        futures.get(2).set("last");

        assertThat(token.state()).isEqualTo(CancellationToken.State.COMPLETED);
    }

    @Test
    void aCompletedAwaitAllParentDoesNotCancelItsChild() {
        timer = Executors.newSingleThreadScheduledExecutor();
        PreparedStates.TokenPair pair = PreparedStates.parentChild();
        List<SettableFuture<String>> futures = PreparedStates.bindAwaitingAll(pair.parent(), 1, timer);

        futures.get(0).setException(new IllegalStateException("member failed"));

        assertThat(pair.parent().state()).isEqualTo(CancellationToken.State.COMPLETED);
        assertThat(pair.child().state()).isEqualTo(CancellationToken.State.RUNNING);
    }

    // ---- Group ----

    @Test
    void aDirectlyCancelledMemberAndAFailingSiblingKeepTheirOwnTerminations() throws Exception {
        runtime = ParRuntime.builder().build();
        SettableFuture<String> first = SettableFuture.create();
        SettableFuture<String> second = SettableFuture.create();
        SettableFuture<String> third = SettableFuture.create();
        TaskGroup<Void> group = runtime.groupDraft("direct-then-failure", TIMEOUT)
                .joinPolicy(JoinPolicy.AWAIT_ALL)
                .adopt(TaskKey.<String>named("m0"), first)
                .adopt(TaskKey.<String>named("m1"), second)
                .adopt(TaskKey.<String>named("m2"), third)
                .submitAll();

        first.cancel(false);
        assertThat(second.isCancelled()).isFalse();
        assertThat(third.isCancelled()).isFalse();
        IllegalStateException failure = new IllegalStateException("m1");
        second.setException(failure);
        assertThat(third.isCancelled()).isFalse();
        third.set("ok");
        TaskGroupResult<Void> result = group.finish();

        TerminationAssertions.assertCancelled(
                result.resultOf("m0").termination(), CancellationReason.Kind.CANCELLED_BY_CALLER);
        TerminationAssertions.assertUserFailure(result.resultOf("m1").termination());
        assertThat(result.resultOf("m2").termination().value()).isEqualTo("ok");
        TerminationAssertions.assertScopeFailed(result.termination());
        assertThat(result.termination().failedTask()).isEqualTo("m1");
        assertThatThrownBy(result::orThrow).isSameAs(failure);
    }

    @Test
    void aDirectlyCancelledMemberWithoutAFailureNamesTheGroupAndOthersStillRun() {
        runtime = ParRuntime.builder().build();
        SettableFuture<String> first = SettableFuture.create();
        SettableFuture<String> second = SettableFuture.create();
        TaskGroup<Void> group = runtime.groupDraft("direct-only", TIMEOUT)
                .joinPolicy(JoinPolicy.AWAIT_ALL)
                .adopt(TaskKey.<String>named("m0"), first)
                .adopt(TaskKey.<String>named("m1"), second)
                .submitAll();

        first.cancel(false);
        assertThat(second.isCancelled()).isFalse();
        second.set("ok");
        TaskGroupResult<Void> result = group.finish();

        assertThat(result.resultOf("m1").termination().value()).isEqualTo("ok");
        TerminationAssertions.assertScopeCancelled(result.termination(), CancellationReason.Kind.CANCELLED_BY_MEMBER);
        assertThat(verifyNotNull(result.termination().cancellationReason()).source())
                .isEqualTo("m0");
    }

    @Test
    void firstDeclaredDirectCancellationWinsOverAnEarlierSiblingAndLaterRequest() {
        runtime = ParRuntime.builder().build();
        SettableFuture<String> first = SettableFuture.create();
        SettableFuture<String> second = SettableFuture.create();
        SettableFuture<String> pending = SettableFuture.create();
        SettableFuture<Void> request = SettableFuture.create();
        TaskKey<String> last = TaskKey.named("pending");
        TaskGroup<Void> group = runtime.groupDraft("cancellation-order", TIMEOUT)
                .joinPolicy(JoinPolicy.AWAIT_ALL)
                .cancelOn(request)
                .adopt(M0, first)
                .adopt(M1, second)
                .adopt(last, pending)
                .submitAll();

        assertThat(second.cancel(false)).isTrue();
        assertThat(first.cancel(false)).isTrue();
        // Keep the group open so the request actually cancels the remaining member.
        assertThat(pending.isDone()).isFalse();
        assertThat(request.set(null)).isTrue();
        TaskGroupResult<Void> result = group.finish();

        assertThat(pending.isCancelled()).isTrue();
        TerminationAssertions.assertCancelled(
                result.resultOf(M0).termination(), CancellationReason.Kind.CANCELLED_BY_CALLER);
        TerminationAssertions.assertCancelled(
                result.resultOf(M1).termination(), CancellationReason.Kind.CANCELLED_BY_CALLER);
        TerminationAssertions.assertCancelled(
                result.resultOf(last).termination(), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        TerminationAssertions.assertScopeCancelled(result.termination(), CancellationReason.Kind.CANCELLED_BY_MEMBER);
        assertThat(verifyNotNull(result.termination().cancellationReason()).source())
                .isEqualTo("m0");
    }

    @Test
    void twoMemberFailuresNameTheFirstInDeclarationOrderWhicheverSettledFirst() {
        runtime = ParRuntime.builder().build();
        SettableFuture<String> first = SettableFuture.create();
        SettableFuture<String> second = SettableFuture.create();
        TaskGroup<Void> group = runtime.groupDraft("two-failures", TIMEOUT)
                .joinPolicy(JoinPolicy.AWAIT_ALL)
                .adopt(TaskKey.<String>named("m0"), first)
                .adopt(TaskKey.<String>named("m1"), second)
                .submitAll();
        IllegalStateException firstFailure = new IllegalStateException("m0");

        second.setException(new IllegalStateException("m1"));
        first.setException(firstFailure);
        TaskGroupResult<Void> result = group.finish();

        assertThat(result.termination().failedTask()).isEqualTo("m0");
        assertThat(result.termination().failure()).isSameAs(firstFailure);
        assertThat(result.failedTaskName()).isEqualTo("m0");
        assertThatThrownBy(result::orThrow).isSameAs(firstFailure);
    }

    @Test
    void aGroupDeadlineAfterAFailureCancelsOnlyUnfinishedMembers() {
        ManualClock clock = new ManualClock();
        runtime = ParRuntime.builder()
                .ticker(clock.ticker())
                .timeoutScheduler(clock.scheduler())
                .build();
        IllegalStateException failure = new IllegalStateException("m0");
        SettableFuture<String> failed = SettableFuture.create();
        SettableFuture<String> succeeded = SettableFuture.create();
        SettableFuture<String> neverSettles = SettableFuture.create();
        TaskGroup<Void> group = runtime.groupDraft("deadline-after-failure", Duration.ofSeconds(5))
                .joinPolicy(JoinPolicy.AWAIT_ALL)
                .adopt(TaskKey.<String>named("m0"), failed)
                .adopt(TaskKey.<String>named("m1"), succeeded)
                .adopt(TaskKey.<String>named("m2"), neverSettles)
                .submitAll();

        failed.setException(failure);
        succeeded.set("ok");
        assertThat(neverSettles.isCancelled()).isFalse();
        clock.advance(Duration.ofSeconds(5));
        TaskGroupResult<Void> result = group.finish();

        TerminationAssertions.assertUserFailure(result.resultOf("m0").termination());
        assertThat(result.resultOf("m1").termination().value()).isEqualTo("ok");
        TerminationAssertions.assertCancelled(
                result.resultOf("m2").termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
        assertThat(neverSettles.isCancelled()).isTrue();
        TerminationAssertions.assertScopeFailed(result.termination());
        assertThat(result.termination().failedTask()).isEqualTo("m0");
    }

    @Test
    void everyMemberSucceedingStillRunsTheCombine() {
        SettableFuture<String> first = SettableFuture.create();
        SettableFuture<String> last = SettableFuture.create();
        TaskGroup<String> group = adoptedPairWithCombine(
                "all-succeed", first, last, values -> values.valueOf(M0) + "+" + values.valueOf(M1));

        first.set("a");
        last.set("b");
        TaskGroupResult<String> result = group.finish();

        assertThat(result.terminalValueOrThrow()).isEqualTo("a+b");
        TerminationAssertions.assertScopeSucceeded(result.termination());
    }

    /**
     * The combine runs on a pool and is still running when the last member's completion returns;
     * the await-all skip must not cancel a combine that every member's success already submitted.
     */
    @Test
    void aRunningCombineAfterEveryMemberSucceededIsNotCancelled() {
        pool = Executors.newFixedThreadPool(1);
        runtime = ParRuntime.builder().register(ParId.of("pool"), pool).build();
        SettableFuture<String> first = SettableFuture.create();
        SettableFuture<String> last = SettableFuture.create();
        CountDownLatch combineStarted = new CountDownLatch(1);
        CountDownLatch releaseCombine = new CountDownLatch(1);
        TaskGroup<String> group = runtime.groupDraft("running-combine", TIMEOUT)
                .joinPolicy(JoinPolicy.AWAIT_ALL)
                .adopt(M0, first)
                .adopt(M1, last)
                .combine(TaskKey.<String>named("combine"), runtime.par(ParId.of("pool")), values -> {
                    combineStarted.countDown();
                    SettleSignallingExecutor.await(releaseCombine);
                    return values.valueOf(M0) + "+" + values.valueOf(M1);
                })
                .submitAll();

        first.set("a");
        last.set("b");
        SettleSignallingExecutor.await(combineStarted);
        releaseCombine.countDown();
        TaskGroupResult<String> result = group.finish();

        assertThat(result.terminalValueOrThrow()).isEqualTo("a+b");
    }

    @Test
    void theLastMemberFailureCancelsTheCombineBeforeConvergence() throws Exception {
        SettableFuture<String> first = SettableFuture.create();
        first.set("ok");
        SettableFuture<String> last = SettableFuture.create();
        AtomicBoolean combineRan = new AtomicBoolean();
        TaskGroup<String> group = adoptedPairWithCombine("last-fails", first, last, values -> {
            combineRan.set(true);
            return "combined";
        });

        last.setException(new IllegalStateException("m1"));

        // The settling thread cancelled the combine and converged the group before returning.
        assertThat(group.convergenceFuture().isDone()).isTrue();
        TaskGroupResult<String> result = group.finish();
        TerminationAssertions.assertCancelled(
                verifyNotNull(result.terminalResult()).termination(), CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
        assertThat(combineRan).isFalse();
        TerminationAssertions.assertScopeFailed(result.termination());
        assertThat(result.failedTaskName()).isEqualTo("m1");
    }

    @Test
    void aSuccessfulLastMemberAfterAnEarlierFailureStillCancelsTheCombine() {
        SettableFuture<String> first = SettableFuture.create();
        SettableFuture<String> last = SettableFuture.create();
        AtomicBoolean combineRan = new AtomicBoolean();
        TaskGroup<String> group = adoptedPairWithCombine("earlier-fails", first, last, values -> {
            combineRan.set(true);
            return "combined";
        });

        first.setException(new IllegalStateException("m0"));
        assertThat(group.convergenceFuture().isDone()).isFalse();
        last.set("ok");

        assertThat(group.convergenceFuture().isDone()).isTrue();
        TaskGroupResult<String> result = group.finish();
        TerminationAssertions.assertCancelled(
                verifyNotNull(result.terminalResult()).termination(), CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
        assertThat(combineRan).isFalse();
        assertThat(result.resultOf("m1").termination().value()).isEqualTo("ok");
        assertThat(result.failedTaskName()).isEqualTo("m0");
    }

    // ---- Batch ----

    @Test
    void mapAndCombineSkipsTheCombineOnceEveryElementSettledWithAFailure() {
        SettleSignallingExecutor executor = signallingPool(3, 3);
        Par par = runtime.par(ParId.of("pool"));
        IllegalStateException failure = new IllegalStateException("element 1");
        AtomicBoolean combineRan = new AtomicBoolean();

        BatchCombinedResult<Integer, Integer> result = par.mapAndCombine(
                Arrays.asList(0, 1, 2),
                index -> {
                    if (index == 1) {
                        executor.markCurrentRun();
                        throw failure;
                    }
                    SettleSignallingExecutor.await(executor.markedRunReturned());
                    return index;
                },
                BatchOptions.timeout("combined", TIMEOUT).joinPolicy(JoinPolicy.AWAIT_ALL),
                par,
                values -> {
                    combineRan.set(true);
                    return values.size();
                });

        assertThat(result.batchResult().results().get(0).termination().value()).isEqualTo(0);
        TerminationAssertions.assertUserFailure(
                result.batchResult().results().get(1).termination());
        assertThat(result.batchResult().results().get(2).termination().value()).isEqualTo(2);
        TerminationAssertions.assertCancelled(
                result.terminalResult().termination(), CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
        assertThat(combineRan).isFalse();
        TerminationAssertions.assertScopeFailed(result.termination());
        assertThatThrownBy(result::orThrow).isSameAs(failure);
    }

    @Test
    void mapAndCombineRunsTheCombineWhenEveryElementSucceeded() {
        pool = Executors.newFixedThreadPool(2);
        runtime = ParRuntime.builder().register(ParId.of("pool"), pool).build();
        Par par = runtime.par(ParId.of("pool"));

        BatchCombinedResult<Integer, Integer> result = par.mapAndCombine(
                Arrays.asList(1, 2, 3),
                index -> index,
                BatchOptions.timeout("all-succeed", TIMEOUT).joinPolicy(JoinPolicy.AWAIT_ALL),
                par,
                values -> values.stream().mapToInt(Integer::intValue).sum());

        assertThat(result.terminalValueOrThrow()).isEqualTo(6);
        TerminationAssertions.assertScopeSucceeded(result.termination());
    }

    @Test
    void theSlidingWindowKeepsRefillingAfterAnElementFails() {
        pool = Executors.newFixedThreadPool(1);
        runtime = ParRuntime.builder().register(ParId.of("pool"), pool).build();

        TaskBatchResult<Integer> result = runtime.par(ParId.of("pool"))
                .map(
                        Arrays.asList(0, 1, 2),
                        index -> {
                            if (index == 0) {
                                throw new IllegalStateException("element 0");
                            }
                            return index;
                        },
                        BatchOptions.timeout("window", TIMEOUT).parallelism(1).joinPolicy(JoinPolicy.AWAIT_ALL));

        TerminationAssertions.assertUserFailure(result.results().get(0).termination());
        assertThat(result.results().get(1).termination().value()).isEqualTo(1);
        assertThat(result.results().get(2).termination().value()).isEqualTo(2);
    }

    @Test
    void aBatchDeadlineAfterAFailureCancelsOnlyUnfinishedElements() throws Exception {
        ManualClock clock = new ManualClock();
        pool = Executors.newFixedThreadPool(2);
        SettleSignallingExecutor executor = new SettleSignallingExecutor(pool, 2);
        runtime = ParRuntime.builder()
                .register(ParId.of("pool"), executor)
                .ticker(clock.ticker())
                .timeoutScheduler(clock.scheduler())
                .build();
        IllegalStateException failure = new IllegalStateException("element 0");
        CountDownLatch secondStarted = new CountDownLatch(1);
        AtomicReference<TaskBatchResult<Integer>> outcome = new AtomicReference<>();
        Thread caller = new Thread(() -> outcome.set(runtime.par(ParId.of("pool"))
                .map(
                        Arrays.asList(0, 1),
                        index -> {
                            if (index == 0) {
                                executor.markCurrentRun();
                                throw failure;
                            }
                            secondStarted.countDown();
                            blockUntilInterrupted();
                            return index;
                        },
                        BatchOptions.timeout("deadline-after-failure", Duration.ofSeconds(5))
                                .joinPolicy(JoinPolicy.AWAIT_ALL))));
        caller.start();

        SettleSignallingExecutor.await(executor.markedRunReturned());
        SettleSignallingExecutor.await(secondStarted);
        clock.advance(Duration.ofSeconds(5));
        caller.join(TimeUnit.SECONDS.toMillis(10));

        assertThat(caller.isAlive()).isFalse();
        TaskBatchResult<Integer> result = verifyNotNull(outcome.get());
        TerminationAssertions.assertUserFailure(result.results().get(0).termination());
        TerminationAssertions.assertCancelled(
                result.results().get(1).termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
        TerminationAssertions.assertScopeFailed(result.termination());
        assertThatThrownBy(result::orThrow).isSameAs(failure);
    }

    /** Several await-all failures are ordinary outcomes; no aggregate may log them at SEVERE. */
    @Test
    void severalElementFailuresUnderAwaitAllAreNotLoggedAsAggregateFailures() {
        pool = Executors.newFixedThreadPool(3);
        runtime = ParRuntime.builder().register(ParId.of("pool"), pool).build();
        Par par = runtime.par(ParId.of("pool"));
        List<LogRecord> logged = new CopyOnWriteArrayList<>();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                logged.add(record);
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        AGGREGATE_FUTURE.addHandler(capture);
        try {
            BatchCombinedResult<Integer, Integer> result = par.mapAndCombine(
                    Arrays.asList(0, 1, 2),
                    index -> {
                        throw new IllegalStateException("element " + index);
                    },
                    BatchOptions.timeout("many-failures", TIMEOUT).joinPolicy(JoinPolicy.AWAIT_ALL),
                    par,
                    values -> values.size());

            assertThat(result.batchResult().terminationKindCounts())
                    .containsEntry(TaskTermination.Kind.FAILED, 3)
                    .hasSize(1);
        } finally {
            AGGREGATE_FUTURE.removeHandler(capture);
        }
        assertThat(logged).extracting(LogRecord::getLevel).doesNotContain(Level.SEVERE);
    }

    @Test
    void cancelOnStillCancelsAnAwaitAllBatch() {
        pool = Executors.newFixedThreadPool(2);
        runtime = ParRuntime.builder().register(ParId.of("pool"), pool).build();
        SettableFuture<Void> stop = SettableFuture.create();
        CountDownLatch bothStarted = new CountDownLatch(2);

        TaskBatchResult<Integer> result = runtime.par(ParId.of("pool"))
                .map(
                        Arrays.asList(0, 1),
                        index -> {
                            bothStarted.countDown();
                            if (index == 0) {
                                SettleSignallingExecutor.await(bothStarted);
                                stop.set(null);
                            }
                            blockUntilInterrupted();
                            return index;
                        },
                        BatchOptions.timeout("cancel-on", TIMEOUT)
                                .cancelOn(stop)
                                .joinPolicy(JoinPolicy.AWAIT_ALL));

        for (ImmediateResult<Integer> element : result.results()) {
            TerminationAssertions.assertCancelled(
                    element.termination(), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        }
        TerminationAssertions.assertScopeCancelled(result.termination(), CancellationReason.Kind.CANCELLED_BY_CALLER);
    }

    @Test
    void anEnclosingScopeStillCancelsAnAwaitAllChild() {
        pool = Executors.newFixedThreadPool(2);
        innerPool = Executors.newFixedThreadPool(1);
        runtime = ParRuntime.builder()
                .register(ParId.of("pool"), pool)
                .register(ParId.of("inner"), innerPool)
                .build();
        Par inner = runtime.par(ParId.of("inner"));
        CountDownLatch innerStarted = new CountDownLatch(1);
        AtomicReference<TaskBatchResult<Integer>> innerResult = new AtomicReference<>();

        TaskBatchResult<Integer> outer = runtime.par(ParId.of("pool"))
                .map(
                        Arrays.asList(0, 1),
                        index -> {
                            if (index == 0) {
                                innerResult.set(inner.map(
                                        Arrays.asList(10),
                                        value -> {
                                            innerStarted.countDown();
                                            blockUntilInterrupted();
                                            return value;
                                        },
                                        BatchOptions.inheritTimeout("inner").joinPolicy(JoinPolicy.AWAIT_ALL)));
                                return index;
                            }
                            SettleSignallingExecutor.await(innerStarted);
                            throw new IllegalStateException("outer sibling");
                        },
                        BatchOptions.timeout("outer", TIMEOUT));

        TerminationAssertions.assertScopeFailed(outer.termination());
        TaskBatchResult<Integer> child = verifyNotNull(innerResult.get());
        TerminationAssertions.assertCancelled(
                child.results().get(0).termination(), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
    }

    @Test
    void theDefaultPolicyIsFailFast() {
        assertThat(BatchOptions.timeout("batch", TIMEOUT).joinPolicy()).isEqualTo(JoinPolicy.FAIL_FAST);
        assertThat(BatchOptions.inheritTimeout("batch").joinPolicy()).isEqualTo(JoinPolicy.FAIL_FAST);
        assertThat(BatchOptions.timeout("batch", TIMEOUT)
                        .joinPolicy(JoinPolicy.AWAIT_ALL)
                        .parallelism(2)
                        .closeGrace(Duration.ZERO)
                        .cancelOn(SettableFuture.create())
                        .joinPolicy())
                .isEqualTo(JoinPolicy.AWAIT_ALL);
    }

    @Test
    void aGroupJoinPolicyIsDeclaredBeforeTheFirstMember() {
        runtime = ParRuntime.builder().build();
        GroupStart start = runtime.group("late", TIMEOUT);
        GroupStep step = start.adopt(TaskKey.<String>named("m0"), SettableFuture.<String>create());

        assertThatThrownBy(() -> start.joinPolicy(JoinPolicy.AWAIT_ALL)).isInstanceOf(IllegalStateException.class);
        assertThat(step).isNotNull();
    }

    /**
     * Submits an {@code AWAIT_ALL} group of two adopted members, {@link #M0} over {@code first} and
     * {@link #M1} over {@code last}, with a combine on a direct executor.
     */
    private TaskGroup<String> adoptedPairWithCombine(
            String name,
            SettableFuture<String> first,
            SettableFuture<String> last,
            Combiner<GroupValues, String> combiner) {
        runtime = ParRuntime.builder()
                .register(
                        ParId.of("direct"), com.google.common.util.concurrent.MoreExecutors.newDirectExecutorService())
                .build();
        return runtime.groupDraft(name, TIMEOUT)
                .joinPolicy(JoinPolicy.AWAIT_ALL)
                .adopt(M0, first)
                .adopt(M1, last)
                .combine(TaskKey.<String>named("combine"), runtime.par(ParId.of("direct")), combiner)
                .submitAll();
    }

    private SettleSignallingExecutor signallingPool(int threads, int expectedHandoffs) {
        pool = Executors.newFixedThreadPool(threads);
        SettleSignallingExecutor executor = new SettleSignallingExecutor(pool, expectedHandoffs);
        runtime = ParRuntime.builder().register(ParId.of("pool"), executor).build();
        return executor;
    }

    private static void blockUntilInterrupted() {
        try {
            new CountDownLatch(1).await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
