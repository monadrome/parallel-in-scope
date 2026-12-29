package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.ABORTED_BY_FAIL_FAST;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_CALLER;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.DEADLINE_EXCEEDED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.google.common.collect.Collections2;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Lists;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Properties of {@code design/batch-terminal-combine.md}. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BatchCombinePropertyTest {
    private enum Outcome {
        VALUE,
        FAIL,
        CANCEL
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void onlyAllSuccessfulElementsReachTheCombineExecutor(JoinPolicy policy) {
        try (BatchCombineFixture fixture = new BatchCombineFixture()) {
            Object repeated = new Object();
            List<Object> replies = Arrays.asList(repeated, null, repeated);
            for (List<Outcome> word :
                    Lists.cartesianProduct(Collections.nCopies(3, ImmutableList.copyOf(Outcome.values())))) {
                for (int width : new int[] {1, 2, 3, 4}) {
                    String input = "word=" + word + ", width=" + width;
                    fixture.mapper.commands.clear();
                    fixture.combiner.commands.clear();
                    fixture.mapper.action = command -> {
                        int index = fixture.mapper.commands.size() - 1;
                        if (word.get(index) == Outcome.CANCEL) {
                            ((Future<?>) command).cancel(true);
                        } else {
                            command.run();
                        }
                    };
                    List<RuntimeException> failures = ImmutableList.of(
                            new IllegalStateException(), new CancellationException(), new IllegalArgumentException());
                    List<List<Object>> arguments = new ArrayList<>();
                    List<Integer> mapperWidths = new ArrayList<>();
                    BatchCombinedResult<Object, Object> result = fixture.map
                            .batch("combine", BatchCombineFixture.LIMIT)
                            .parallelism(width)
                            .joinPolicy(policy)
                            .map(BatchCombineFixture.INPUT, i -> {
                                mapperWidths.add(verifyNotNull(TaskExecutionContext.current())
                                        .multiTaskContext()
                                        .effectiveParallelism());
                                if (word.get(i) == Outcome.FAIL) {
                                    throw failures.get(i);
                                }
                                return replies.get(i);
                            })
                            .combine(fixture.combine, values -> {
                                arguments.add(new ArrayList<>(verifyNotNull(values)));
                                return (Object) null;
                            })
                            .runAll();
                    int firstMiss = 0;
                    while (firstMiss < word.size() && word.get(firstMiss) == Outcome.VALUE) {
                        firstMiss++;
                    }
                    boolean success = firstMiss == word.size();
                    int settled = policy == JoinPolicy.AWAIT_ALL || success ? word.size() : firstMiss + 1;
                    assertEquals(settled, fixture.mapper.commands.size(), input);
                    int bodies = settled - Collections.frequency(word.subList(0, settled), Outcome.CANCEL);
                    assertEquals(Collections.nCopies(bodies, Math.min(width, word.size())), mapperWidths, input);
                    assertEquals(success ? 1 : 0, fixture.combiner.commands.size(), input);
                    assertEquals(success ? 1 : 0, arguments.size(), input);
                    for (int i = 0; i < word.size(); i++) {
                        ImmediateResult<Object> item =
                                result.batchResult().results().get(i);
                        TaskExitObservation<Object> observation =
                                verifyNotNull(result.batchResult().completions().get(i));
                        assertSame(item.termination(), observation.termination(), input);
                        if (i >= settled) {
                            TerminationAssertions.assertCancelled(item.termination(), ABORTED_BY_FAIL_FAST);
                        } else if (word.get(i) == Outcome.CANCEL) {
                            TerminationAssertions.assertCancelled(item.termination(), CANCELLED_BY_CALLER);
                        } else if (word.get(i) == Outcome.FAIL) {
                            assertSame(failures.get(i), observation.failure(), input);
                            assertSame(failures.get(i), item.throwable(), input);
                            TerminationAssertions.assertUserFailure(item.termination());
                        } else {
                            assertTrue(item.successful(), input);
                            assertSame(replies.get(i), observation.result(), input);
                        }
                    }
                    assertSame(
                            result.terminalResult().termination(),
                            verifyNotNull(result.terminal()).termination(),
                            input);
                    if (success) {
                        assertEquals(Collections.singletonList(replies), arguments, input);
                        assertNull(result.terminalValueOrThrow(), input);
                        assertTrue(result.terminalResult().successful(), input);
                    } else {
                        TerminationAssertions.assertCancelled(
                                result.terminalResult().termination(), ABORTED_BY_FAIL_FAST);
                        int failed = word.subList(0, settled).indexOf(Outcome.FAIL);
                        if (failed < 0) {
                            assertThrows(CancellationException.class, result::terminalValueOrThrow, input);
                        } else {
                            assertSame(
                                    failures.get(failed), result.termination().failure(), input);
                            assertSame(
                                    failures.get(failed),
                                    assertThrows(RuntimeException.class, result::terminalValueOrThrow, input),
                                    input);
                        }
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void everyCompletionOrderYieldsTheSameNullableProjection(JoinPolicy policy) {
        try (BatchCombineFixture fixture = new BatchCombineFixture()) {
            Object repeated = new Object();
            List<Object> values = Arrays.asList(repeated, new Object(), null, repeated);
            ImmutableList<Integer> positions = ImmutableList.of(0, 1, 2, 3);
            for (List<Integer> order : Collections2.permutations(positions)) {
                fixture.mapper.commands.clear();
                fixture.combiner.commands.clear();
                fixture.mapper.action = command -> {
                    if (fixture.mapper.commands.size() == positions.size()) {
                        order.forEach(i -> fixture.mapper.commands.get(i).run());
                    }
                };
                List<Integer> entered = new ArrayList<>();
                AtomicInteger combines = new AtomicInteger();
                List<Integer> settledAtCombine = new ArrayList<>();
                fixture.combiner.action = command -> {
                    settledAtCombine.add((int) fixture.mapper.commands.stream()
                            .filter(c -> ((Future<?>) c).isDone())
                            .count());
                    command.run();
                };
                BatchCombinedResult<Object, List<Object>> result = fixture.map
                        .batch("projection", BatchCombineFixture.LIMIT)
                        .joinPolicy(policy)
                        .map(positions, i -> {
                            entered.add(i);
                            return values.get(i);
                        })
                        .<List<Object>>combine(fixture.combine, replies -> {
                            combines.incrementAndGet();
                            return new ArrayList<>(verifyNotNull(replies));
                        })
                        .runAll();
                assertEquals(order, entered);
                assertEquals(Collections.singletonList(4), settledAtCombine);
                assertEquals(values, result.terminalValueOrThrow());
                assertEquals(values, result.batchResult().valuesOrThrow());
                assertSame(result, result.orThrow());
                assertEquals(values, result.terminalValueOrThrow());
                assertEquals(1, combines.get());
            }
        }
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void cancellationAtTheCombineExecutorLeavesSuccessfulElementsReadable(JoinPolicy policy) {
        try (BatchCombineFixture fixture = new BatchCombineFixture()) {
            for (int mask = 0; mask < 1 << BatchCombineFixture.INPUT.size(); mask++) {
                String input = "null mask=" + mask;
                List<Integer> expected = new ArrayList<>();
                for (int position : BatchCombineFixture.INPUT) {
                    expected.add((mask & (1 << position)) == 0 ? position : null);
                }
                SettableFuture<Void> stop = SettableFuture.create();
                AtomicInteger entries = new AtomicInteger();
                fixture.combiner.commands.clear();
                fixture.combiner.action = command -> stop.set(null);
                BatchCombinedResult<Integer, Integer> result = fixture.map
                        .batch("assembly", BatchCombineFixture.LIMIT)
                        .joinPolicy(policy)
                        .cancelOn(stop)
                        .map(BatchCombineFixture.INPUT, expected::get)
                        .combine(fixture.combine, values -> entries.incrementAndGet())
                        .runAll();
                assertEquals(1, fixture.combiner.commands.size(), input);
                fixture.combiner.commands.get(0).run();
                TaskBatchResult<Integer> elements = result.batchResult();
                TerminationAssertions.assertScopeCancelled(elements.termination(), CANCELLED_BY_CALLER);
                TerminationAssertions.assertScopeCancelled(result.termination(), CANCELLED_BY_CALLER);
                TerminationAssertions.assertCancelled(result.terminalResult().termination(), CANCELLED_BY_PARENT_SCOPE);
                assertEquals(
                        Map.of(TaskTermination.Kind.SUCCESS, BatchCombineFixture.INPUT.size()),
                        elements.terminationKindCounts(),
                        input);
                assertEquals(expected, elements.valuesOrThrow(), input);
                assertSame(elements, elements.orThrow(), input);
                assertThrows(CancellationException.class, result::orThrow, input);
                assertThrows(CancellationException.class, result::terminalValueOrThrow, input);
                assertEquals(0, entries.get(), input);
            }
        }
    }

    enum HandoffFailure {
        NONE,
        BEFORE,
        AFTER
    }

    @ParameterizedTest
    @EnumSource(HandoffFailure.class)
    void onlyARejectionBeforeExecutionCanReplaceThePlannedOutcome(HandoffFailure handoff) {
        try (BatchCombineFixture fixture = new BatchCombineFixture()) {
            for (Throwable problem : Arrays.asList(
                    null,
                    new Exception(),
                    new TimeoutException(),
                    new CancellationException(),
                    new IllegalStateException(),
                    new AssertionError())) {
                String input = handoff + ", problem=" + problem;
                AtomicInteger calls = new AtomicInteger();
                RejectedExecutionException rejection = new RejectedExecutionException();
                fixture.combiner.commands.clear();
                fixture.combiner.action = command -> {
                    if (handoff != HandoffFailure.BEFORE) {
                        command.run();
                    }
                    if (handoff != HandoffFailure.NONE) {
                        throw rejection;
                    }
                };
                BatchCombinedResult<Integer, Integer> result = fixture.map
                        .batch("assembly", BatchCombineFixture.LIMIT)
                        .map(BatchCombineFixture.INPUT, i -> i)
                        .combine(fixture.combine, values -> {
                            calls.incrementAndGet();
                            if (problem != null) {
                                PreparedStates.throwUnchecked(problem);
                            }
                            return 6;
                        })
                        .runAll();
                assertEquals(1, fixture.combiner.commands.size(), input);
                assertEquals(BatchCombineFixture.INPUT, result.batchResult().valuesOrThrow(), input);
                assertEquals(
                        Map.of(TaskTermination.Kind.SUCCESS, 3),
                        result.batchResult().terminationKindCounts(),
                        input);
                assertSame(
                        result.terminalResult().termination(),
                        verifyNotNull(result.terminal()).termination(),
                        input);
                if (handoff == HandoffFailure.BEFORE) {
                    TerminationAssertions.assertSubmissionFailure(
                            result.terminalResult().termination());
                    assertSame(
                            rejection,
                            assertThrows(SubmissionException.class, result::terminalValueOrThrow, input)
                                    .getCause(),
                            input);
                } else if (problem == null) {
                    assertEquals(6, result.terminalValueOrThrow(), input);
                } else {
                    TerminationAssertions.assertUserFailure(
                            result.terminalResult().termination());
                    assertSame(problem, result.terminalResult().throwable(), input);
                    assertSame(problem, result.termination().failure(), input);
                    assertSame(problem, verifyNotNull(result.terminal()).failure(), input);
                    if (problem instanceof RuntimeException || problem instanceof Error) {
                        assertSame(
                                problem, assertThrows(problem.getClass(), result::terminalValueOrThrow, input), input);
                    } else {
                        assertSame(
                                problem,
                                assertThrows(CompletionException.class, result::terminalValueOrThrow, input)
                                        .getCause(),
                                input);
                    }
                }
                assertEquals(handoff == HandoffFailure.BEFORE ? 0 : 1, calls.get(), input);
            }
        }
    }

    @Test
    void queueTimeAndMappingTimeShareOneBudget() {
        try (BatchCombineFixture fixture = new BatchCombineFixture()) {
            for (int mapping : new int[] {1, 5, 9}) {
                for (int elapsed : new int[] {9, 10, 11}) {
                    String input = "mapping=" + mapping + ", elapsed=" + elapsed;
                    AtomicInteger entered = new AtomicInteger();
                    fixture.combiner.commands.clear();
                    fixture.combiner.action = command -> {
                        fixture.clock.advance(Duration.ofSeconds(elapsed - mapping));
                        command.run();
                    };
                    BatchCombinedResult<Integer, Integer> result = fixture.map
                            .batch("budget", BatchCombineFixture.LIMIT)
                            .map(Collections.singleton(1), i -> {
                                fixture.clock.advance(Duration.ofSeconds(mapping));
                                return i;
                            })
                            .combine(fixture.combine, values -> entered.incrementAndGet())
                            .runAll();
                    assertEquals(1, fixture.combiner.commands.size(), input);
                    if (elapsed < BatchCombineFixture.LIMIT.toSeconds()) {
                        assertEquals(1, result.terminalValueOrThrow(), input);
                    } else {
                        TerminationAssertions.assertCancelled(
                                result.terminalResult().termination(), DEADLINE_EXCEEDED);
                        TerminationAssertions.assertScopeCancelled(result.termination(), DEADLINE_EXCEEDED);
                        assertEquals(0, entered.get(), input);
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theCombineCheckpointCanDiscoverTheSharedDeadlineBeforeItsTimer(boolean inherited) {
        try (BatchCombineFixture fixture = new BatchCombineFixture()) {
            for (int elapsed : new int[] {9, 10, 11}) {
                BatchStart child = inherited
                        ? fixture.map.batchInheriting("nested")
                        : fixture.map.batch("nested", BatchCombineFixture.LIMIT);
                BatchCombinedResult<Integer, Integer> result = fixture.map
                        .batch("parent", BatchCombineFixture.LIMIT)
                        .map(
                                Collections.singleton(1),
                                i -> child.map(BatchCombineFixture.INPUT, x -> x)
                                        .combine(fixture.combine, values -> {
                                            fixture.clock.advanceWithoutFiring(Duration.ofSeconds(elapsed));
                                            Checkpoints.checkpoint();
                                            return 7;
                                        })
                                        .runAll())
                        .runAll()
                        .valuesOrThrow()
                        .get(0);
                if (elapsed < BatchCombineFixture.LIMIT.toSeconds()) {
                    assertEquals(7, result.terminalValueOrThrow());
                } else {
                    TerminationAssertions.assertScopeCancelled(result.termination(), DEADLINE_EXCEEDED);
                    TerminationAssertions.assertCancelled(
                            result.terminalResult().termination(), DEADLINE_EXCEEDED);
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3})
    void mapperRefillAndCombineUseTheAdmittingCallersTtlAndRestoreTheWorker(int width) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        TransmittableThreadLocal<String> ttl = new TransmittableThreadLocal<>();
        try (ParRuntime scoped =
                ParRuntime.builder().register(BatchCombineFixture.MAPPERS, pool).build()) {
            pool.submit(() -> ttl.set("worker")).get(5, TimeUnit.SECONDS);
            Par par = scoped.par(BatchCombineFixture.MAPPERS);
            ttl.set("declared");
            CombinedBatch<String, String> draft = par.batch("context", BatchCombineFixture.LIMIT)
                    .parallelism(width)
                    .map(BatchCombineFixture.INPUT, i -> {
                        String value = ttl.get();
                        ttl.set("changed by mapper");
                        return value;
                    })
                    .combine(par, values -> {
                        String value = ttl.get();
                        ttl.set("changed by combine");
                        return value;
                    });
            ttl.set("admitted");
            BatchCombinedResult<String, String> result = draft.runAll();
            assertEquals(
                    Collections.nCopies(BatchCombineFixture.INPUT.size(), "admitted"),
                    result.batchResult().valuesOrThrow());
            assertEquals("admitted", result.terminalValueOrThrow());
            assertEquals("admitted", ttl.get());
            assertEquals("worker", pool.submit(ttl::get).get(5, TimeUnit.SECONDS));
        } finally {
            ttl.remove();
            pool.shutdownNow();
        }
    }
}
