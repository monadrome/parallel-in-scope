package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.ABORTED_BY_FAIL_FAST;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_CALLER;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.BatchAdmissionFixture.CountingExecutor;
import io.github.monadrome.parallelinscope.BatchAdmissionFixture.Terminal;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Properties of {@code design/cancellation-propagation.md}. */
class CancellationPropagationPolicyPropertyTest {
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @EnumSource(Terminal.class)
    void everyPrecompletedSourceStopsAllBoundPositionsBeforeHandoff(Terminal terminal) throws Exception {
        CountingExecutor executor = new CountingExecutor();
        try (ParRuntime runtime = ParRuntime.builder()
                .register(BatchAdmissionFixture.ID, executor)
                .build()) {
            Par par = runtime.par(BatchAdmissionFixture.ID);
            for (JoinPolicy policy : terminal == Terminal.RACE
                    ? Collections.singleton(JoinPolicy.FAIL_FAST)
                    : ImmutableList.copyOf(JoinPolicy.values())) {
                for (TaskTermination.Kind completion : TaskTermination.Kind.values()) {
                    String input = "policy=" + policy + ", source=" + completion;
                    SettableFuture<Integer> source = SettableFuture.create();
                    IllegalStateException problem = new IllegalStateException();
                    if (completion == TaskTermination.Kind.FAILED) {
                        source.setException(problem);
                    } else if (completion == TaskTermination.Kind.CANCELLED) {
                        source.cancel(false);
                    } else {
                        source.set(7);
                    }
                    AtomicInteger calls = new AtomicInteger();
                    MappedBatch<Integer> mapped = par.batch("admission", BatchAdmissionFixture.LIMIT)
                            .parallelism(1)
                            .cancelOn(source)
                            .joinPolicy(policy)
                            .map(BatchAdmissionFixture.INPUT, i -> calls.incrementAndGet());
                    List<ImmediateResult<Integer>> results;
                    ScopeTermination scope;
                    if (terminal == Terminal.RACE) {
                        BatchRaceResult<Integer> result = mapped.raceK(1);
                        results = result.results();
                        scope = result.termination();
                        assertTrue(result.winnerIndices().isEmpty(), input);
                    } else if (terminal == Terminal.COMBINE) {
                        BatchCombinedResult<Integer, Integer> result = mapped.combine(
                                        par, values -> calls.incrementAndGet())
                                .runAll();
                        results = result.batchResult().results();
                        scope = result.termination();
                        assertParentCancellation(result.terminalResult(), input);
                    } else {
                        TaskBatchResult<Integer> result = mapped.runAll();
                        results = result.results();
                        scope = result.termination();
                    }
                    TerminationAssertions.assertScopeCancelled(scope, CANCELLED_BY_CALLER);
                    assertEquals(
                            "admission",
                            verifyNotNull(scope.cancellationReason()).source(),
                            input);
                    assertEquals(BatchAdmissionFixture.INPUT.size(), results.size(), input);
                    for (ImmediateResult<Integer> item : results) {
                        assertParentCancellation(item, input);
                    }
                    assertEquals(0, calls.get(), input);
                    assertEquals(0, executor.handoffs, input);
                    if (completion == TaskTermination.Kind.FAILED) {
                        assertSame(
                                problem,
                                assertThrows(ExecutionException.class, source::get, input)
                                        .getCause(),
                                input);
                    } else if (completion == TaskTermination.Kind.CANCELLED) {
                        assertTrue(source.isCancelled(), input);
                    } else {
                        assertEquals(7, source.get(1, TimeUnit.SECONDS), input);
                    }
                }
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private static void assertParentCancellation(ImmediateResult<Integer> item, String input) {
        TerminationAssertions.assertCancelled(item.termination(), CANCELLED_BY_PARENT_SCOPE);
        assertEquals("admission", verifyNotNull(item.cancellationReason()).source(), input);
    }

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @EnumSource(Terminal.class)
    void failedAssemblyDetachesTheRequestWhileTimeoutNotificationIsPaused(Terminal terminal) throws Exception {
        ManualClock clock = new ManualClock();
        SettableFuture<Void> source = SettableFuture.create();
        List<Runnable> registered = new ArrayList<>();
        SimpleForwardingListenableFuture<Void> request = new SimpleForwardingListenableFuture<Void>(source) {
            @Override
            public void addListener(Runnable listener, Executor executor) {
                registered.add(listener);
                super.addListener(listener, executor);
            }
        };
        CountDownLatch committed = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Boolean> resumed = new CompletableFuture<>();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        AssertionError failure = new AssertionError("assembly");
        try (ParRuntime runtime = ParRuntime.builder()
                        .register(BatchAdmissionFixture.ID, worker)
                        .ticker(clock.ticker())
                        .timeoutScheduler(clock.scheduler())
                        .build();
                AutoCloseable ignored = PreparedStates.failBatchAssembly(committed, failure)) {
            Par par = runtime.par(BatchAdmissionFixture.ID);
            MappedBatch<Integer> mapped = par.batch("assembly", BatchAdmissionFixture.LIMIT)
                    .closeGrace(Duration.ZERO)
                    .cancelOn(request)
                    .map(List.of(1), value -> {
                        CancellationToken token = verifyNotNull(TaskExecutionContext.current())
                                .multiTaskContext()
                                .cancellationToken();
                        pauseTimeoutWinner(token, committed, release, resumed);
                        clock.advanceWithoutFiring(BatchAdmissionFixture.LIMIT);
                        Checkpoints.checkpoint();
                        return value;
                    });
            try {
                assertSame(
                        failure,
                        assertThrows(AssertionError.class, () -> terminal.run(par, mapped, new AtomicInteger())));
                // Only startup recovery can detach the request before the winner resumes.
                assertFalse(source.isDone());
                assertEquals(1, registered.size());
                BatchAdmissionFixture.assertRequestDetached(registered.get(0), terminal.name());
                assertFalse(resumed.isDone());
            } finally {
                release.countDown();
            }
            assertTrue(resumed.get(5, TimeUnit.SECONDS));
            runtime.close();
            assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(5)));
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }

    private static void pauseTimeoutWinner(
            CancellationToken token,
            CountDownLatch committed,
            CountDownLatch release,
            CompletableFuture<Boolean> resumed) {
        try {
            Field field = CancellationToken.class.getDeclaredField("state");
            field.setAccessible(true);
            @SuppressWarnings("unchecked")
            AtomicReference<CancellationToken.State> state =
                    spy((AtomicReference<CancellationToken.State>) field.get(token));
            field.set(token, state);
            doAnswer(call -> {
                        boolean won = (boolean) call.callRealMethod();
                        if (won) {
                            committed.countDown();
                            resumed.complete(Uninterruptibles.awaitUninterruptibly(release, 10, TimeUnit.SECONDS));
                        }
                        return won;
                    })
                    .when(state)
                    .compareAndSet(CancellationToken.State.RUNNING, CancellationToken.State.TIMEOUT);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void theInnerBatchChoosesItsOwnPolicy(JoinPolicy parent) {
        try (BatchCombineFixture fixture = new BatchCombineFixture()) {
            for (JoinPolicy policy : Arrays.asList(null, JoinPolicy.FAIL_FAST, JoinPolicy.AWAIT_ALL)) {
                List<Integer> entered = new ArrayList<>();
                TaskBatchResult<Integer> outer = fixture.map
                        .batch("parent", BatchCombineFixture.LIMIT)
                        .joinPolicy(parent)
                        .map(Collections.singleton(1), ignored -> {
                            BatchStart inner =
                                    fixture.map.batchInheriting("child").parallelism(1);
                            if (policy != null) {
                                inner.joinPolicy(policy);
                            }
                            return inner.map(BatchCombineFixture.INPUT, i -> {
                                                entered.add(i);
                                                if (i == 0) {
                                                    throw new IllegalStateException();
                                                }
                                                return i;
                                            })
                                            .runAll()
                                            .failedTaskResult()
                                            .isPresent()
                                    ? 1
                                    : 0;
                        })
                        .runAll();
                assertEquals(Collections.singletonList(1), outer.valuesOrThrow());
                assertEquals(
                        policy == JoinPolicy.AWAIT_ALL ? BatchCombineFixture.INPUT : Collections.singletonList(0),
                        entered);
            }
        }
    }

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @ValueSource(ints = {2, 3})
    void settlingLaterPositionsEitherRefillsOrStopsAccordingToPolicy(int width) throws Exception {
        try (BatchQueueFixture fixture = new BatchQueueFixture()) {
            // Leave position zero queued. Every release below can exercise refill without its predecessor.
            for (JoinPolicy policy : Arrays.asList(null, JoinPolicy.FAIL_FAST, JoinPolicy.AWAIT_ALL)) {
                for (int index : new int[] {1, 2}) {
                    for (Exception failure :
                            Arrays.asList(null, new CancellationException(), new InterruptedException())) {
                        String input = "policy=" + policy + ", trigger=" + index + ", failure=" + failure;
                        fixture.queue.reset();
                        BatchOptions options = policy == null
                                ? BatchQueueFixture.OPTIONS
                                : BatchQueueFixture.OPTIONS.joinPolicy(policy);
                        TaskBatch<Integer> batch = fixture.par.submitBatch(
                                BatchQueueFixture.INPUT,
                                i -> {
                                    if (i == index && failure != null) {
                                        PreparedStates.throwUnchecked(failure);
                                    }
                                    return i;
                                },
                                options.parallelism(width));
                        boolean stop = policy != JoinPolicy.AWAIT_ALL;
                        for (int i = 1; i < BatchQueueFixture.INPUT.size(); i++) {
                            assertEquals(
                                    Math.min(BatchQueueFixture.INPUT.size(), width + i - 1),
                                    fixture.queue.accepted.size(),
                                    input);
                            if (i == index && failure == null) {
                                assertTrue(batch.results().get(i).cancel(true), input);
                            } else {
                                fixture.queue.accepted.get(i).run();
                            }
                            if (i == index && stop) {
                                assertEquals(width + index - 1, fixture.queue.accepted.size(), input);
                                break;
                            }
                            assertFalse(batch.results().get(0).isDone(), input);
                        }
                        fixture.queue.accepted.forEach(Runnable::run);
                        assertTrue(batch.awaitExecutionExit(Duration.ZERO), input);
                        TaskBatchResult<Integer> frozen = batch.finish();
                        for (int i = 0; i < BatchQueueFixture.INPUT.size(); i++) {
                            ImmediateResult<Integer> item = frozen.results().get(i);
                            TaskExitObservation<Integer> observation =
                                    frozen.completions().get(i);
                            assertSame(item.termination(), observation.termination(), input);
                            if (i == index && failure == null) {
                                TerminationAssertions.assertCancelled(item.termination(), CANCELLED_BY_CALLER);
                            } else if (i == index) {
                                TerminationAssertions.assertUserFailure(item.termination());
                                assertSame(failure, item.throwable(), input);
                                assertSame(failure, observation.failure(), input);
                            } else if (stop && (i == 0 || i > index)) {
                                TerminationAssertions.assertCancelled(item.termination(), ABORTED_BY_FAIL_FAST);
                            } else {
                                assertEquals(i, item.termination().value(), input);
                            }
                        }
                        if (failure == null) {
                            TerminationAssertions.assertScopeCancelled(frozen.termination(), CANCELLED_BY_CALLER);
                            Throwable first =
                                    frozen.results().get(stop ? 0 : index).throwable();
                            assertSame(first, assertThrows(CancellationException.class, frozen::orThrow), input);
                            assertSame(first, assertThrows(CancellationException.class, frozen::valuesOrThrow), input);
                        } else {
                            assertSame(failure, frozen.termination().failure(), input);
                        }
                    }
                }
            }
        }
    }

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void theChildSelectsItsOwnJoinPolicyEvenWhenTheParentAwaitsAll(JoinPolicy outer) {
        try (GroupScheduleFixture fixture = new GroupScheduleFixture()) {
            for (String option : List.of("default", "explicit-fast", "await")) {
                AtomicInteger calls = new AtomicInteger();
                TaskGroupResult<Void> result = fixture.runtime
                        .group("outer", GroupScheduleFixture.LIMIT)
                        .joinPolicy(outer)
                        .par(GroupScheduleFixture.FIRST, fixture.direct, () -> {
                            GroupStart child = fixture.runtime.groupInheriting("child");
                            if (!option.equals("default")) {
                                child.joinPolicy(option.equals("await") ? JoinPolicy.AWAIT_ALL : JoinPolicy.FAIL_FAST);
                            }
                            IllegalArgumentException failure = new IllegalArgumentException("child");
                            TaskGroupResult<String> nested = child.par(
                                            GroupScheduleFixture.FIRST, fixture.direct, () -> {
                                                throw failure;
                                            })
                                    .par(
                                            GroupScheduleFixture.SECOND,
                                            fixture.direct,
                                            () -> "body-" + calls.incrementAndGet())
                                    .combine(
                                            GroupScheduleFixture.END,
                                            fixture.direct,
                                            values -> "end-" + calls.incrementAndGet())
                                    .runAll();
                            assertSame(
                                    failure,
                                    nested.resultOf(GroupScheduleFixture.FIRST).throwable());
                            if (option.equals("await")) {
                                assertEquals(
                                        "body-1",
                                        nested.resultOf(GroupScheduleFixture.SECOND)
                                                .valueOrThrow());
                            } else {
                                assertEquals(
                                        CancellationReason.Kind.ABORTED_BY_FAIL_FAST,
                                        verifyNotNull(nested.resultOf(GroupScheduleFixture.SECOND)
                                                        .cancellationReason())
                                                .kind());
                            }
                            assertEquals(
                                    CancellationReason.Kind.ABORTED_BY_FAIL_FAST,
                                    verifyNotNull(nested.resultOf(GroupScheduleFixture.END)
                                                    .cancellationReason())
                                            .kind());
                            Checkpoints.checkpoint();
                            return "survived";
                        })
                        .runAll();
                assertEquals("survived", result.valuesOrThrow().valueOf(GroupScheduleFixture.FIRST), option);
                assertEquals(option.equals("await") ? 1 : 0, calls.get(), option);
            }
        }
    }

    @Test
    void firstNonSuccessOrFullSettlementDecidesEachPrefix() {
        for (JoinPolicy policy : JoinPolicy.values()) {
            for (int prebound = 0; prebound <= 3; prebound++) {
                for (int word = 0; word < 27; word++) {
                    checkJoin(policy, prebound, word);
                }
            }
        }
    }

    private static void checkJoin(JoinPolicy policy, int prebound, int word) {
        List<SettableFuture<Object>> tasks =
                List.of(SettableFuture.create(), SettableFuture.create(), SettableFuture.create());
        CancellationToken token = CancellationToken.create();
        var timer = new ManualClock().scheduler();
        var submission = SettableFuture.create();
        ListenableFuture<?> drained = null;
        boolean failed = false;
        int digits = word;
        for (int count = 0; count <= tasks.size(); count++) {
            if (count == prebound) drained = ScopeJoin.bind(token, tasks, submission, timer, policy);
            if (count >= prebound) {
                assertThat(drained).isNotNull();
                String input = "policy=" + policy + ", word=" + word + ", prebound=" + prebound + ", settled=" + count;
                if (failed && policy == JoinPolicy.FAIL_FAST) {
                    assertThat(token.state()).as(input).isEqualTo(CancellationToken.State.FAIL_FAST);
                    assertThat(drained.isDone()).as(input).isTrue();
                    assertThat(submission.isCancelled()).as(input).isTrue();
                    for (int i = count; i < tasks.size(); i++)
                        assertThat(tasks.get(i).isCancelled()).as(input).isTrue();
                    return;
                }
                boolean complete = count == tasks.size();
                assertThat(token.state())
                        .as(input)
                        .isEqualTo(complete ? CancellationToken.State.COMPLETED : CancellationToken.State.RUNNING);
                assertThat(drained.isDone()).as(input).isFalse();
                for (int i = count; i < tasks.size(); i++)
                    assertThat(tasks.get(i).isDone()).as(input).isFalse();
                if (complete) {
                    submission.set(null);
                    assertThat(drained.isDone()).as(input).isTrue();
                    return;
                }
            }
            int outcome = digits % 3;
            digits /= 3;
            failed |= outcome != 0;
            if (outcome == 0) tasks.get(count).set(count);
            else if (outcome == 1) tasks.get(count).setException(new IllegalStateException());
            else tasks.get(count).cancel(false);
        }
    }

    @Test
    @SuppressWarnings("OverrideThrowableToString") // Count accidental rendering, including by adapters.
    void aggregationDoesNotRenderPreservedFailuresOrChangeTheirIdentity() {
        for (boolean wrapped : List.of(false, true)) {
            for (boolean settled : List.of(false, true)) {
                AtomicInteger renders = new AtomicInteger();
                var failure = new IllegalStateException() {
                    @Override
                    public String toString() {
                        renders.incrementAndGet();
                        return "failure";
                    }
                };
                var source = ExecutionPhaseHintFuture.<Integer>create(() -> {
                    throw failure;
                });
                ListenableFuture<Integer> input =
                        wrapped ? Task.of("source", CancellationToken.create(), source) : source;
                if (settled) source.run();
                var all = ScopeJoin.allSettled(List.of(input, Futures.immediateFuture(1)));
                assertThat(all.isDone()).isEqualTo(settled);
                if (!settled) source.run();
                assertThat(all.isDone()).isTrue();
                assertThat(FailurePreservingFuture.settledResult(source).throwable())
                        .isSameAs(failure);
                assertThat(renders).hasValue(0);
            }
        }
    }

    @Test
    void eachRequestSignalCancelsOnlyItsOwnDerivedOptions() {
        for (int first : List.of(0, 1)) {
            for (int a = 0; a < 3; a++) {
                for (int b = 0; b < 3; b++) {
                    var base = BatchOptions.inheritTimeout("request");
                    var sources = List.of(SettableFuture.create(), SettableFuture.create());
                    var tokens = List.of(CancellationToken.create(), CancellationToken.create());
                    var versions = List.of(base.cancelOn(sources.get(0)), base.cancelOn(sources.get(1)));
                    var untouched = CancellationToken.create();
                    assertThat(base.admitCancellation(untouched)).isNull();
                    for (int i : List.of(0, 1))
                        assertThat(versions.get(i).admitCancellation(tokens.get(i)))
                                .isNotNull();
                    complete(sources.get(first), a);
                    assertThat(tokens.get(first).cancelledByCaller()).isTrue();
                    assertThat(tokens.get(1 - first).state()).isEqualTo(CancellationToken.State.RUNNING);
                    assertThat(sources.get(1 - first).isDone()).isFalse();
                    complete(sources.get(1 - first), b);
                    assertThat(tokens.get(1 - first).cancelledByCaller()).isTrue();
                    assertThat(untouched.state()).isEqualTo(CancellationToken.State.RUNNING);
                    assertThat(sources.get(first).isCancelled()).isEqualTo(a == 2);
                    assertThat(sources.get(1 - first).isCancelled()).isEqualTo(b == 2);
                }
            }
        }
    }

    private static void complete(SettableFuture<Object> source, int state) {
        if (state == 0) assertThat(source.set(null)).isTrue();
        else if (state == 1)
            assertThat(source.setException(new IllegalStateException())).isTrue();
        else assertThat(source.cancel(false)).isTrue();
    }
}
