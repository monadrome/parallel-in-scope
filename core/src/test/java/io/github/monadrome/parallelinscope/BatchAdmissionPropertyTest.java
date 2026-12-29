package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_CALLER;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BatchAdmissionPropertyTest {
    private static final ParId ID = ParId.of("worker");
    private static final Duration LIMIT = Duration.ofSeconds(15);
    private static final ImmutableList<Integer> INPUT = ImmutableList.of(0, 1, 2);
    private static final ScopeLocal<String> KEY = ScopeLocal.named("key");

    enum Terminal {
        ALL,
        COMBINE,
        RACE;

        ScopeTermination run(Par par, MappedBatch<Integer> mapped, AtomicInteger calls) {
            if (this == COMBINE) {
                return mapped.combine(par, values -> calls.incrementAndGet())
                        .runAll()
                        .termination();
            } else if (this == RACE) {
                return mapped.raceK(1).termination();
            } else {
                return mapped.runAll().termination();
            }
        }
    }

    private static final class CountingExecutor extends ForwardingExecutorService {
        private final ExecutorService direct = MoreExecutors.newDirectExecutorService();
        private int handoffs;

        @Override
        protected ExecutorService delegate() {
            return direct;
        }

        @Override
        public void execute(Runnable command) {
            handoffs++;
            command.run();
        }
    }

    @ParameterizedTest
    @EnumSource(Terminal.class)
    void everyPrecompletedSourceStopsAllBoundPositionsBeforeHandoff(Terminal terminal) throws Exception {
        CountingExecutor executor = new CountingExecutor();
        try (ParRuntime runtime = ParRuntime.builder().register(ID, executor).build()) {
            Par par = runtime.par(ID);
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
                    MappedBatch<Integer> mapped = par.batch("admission", LIMIT)
                            .parallelism(1)
                            .cancelOn(source)
                            .joinPolicy(policy)
                            .map(INPUT, i -> calls.incrementAndGet());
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
                    assertEquals(INPUT.size(), results.size(), input);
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

    private enum Failure {
        PREPARATION,
        REGISTRATION,
        DEADLINE
    }

    @ParameterizedTest
    @EnumSource(Terminal.class)
    void startupFailureLeavesNoPreparedWorkOrLiveBindings(Terminal terminal) throws Exception {
        for (Failure stage : Failure.values()) {
            // A singleton puts the combine at the second preparation captured by the fixture.
            List<Integer> inputs =
                    stage == Failure.PREPARATION && terminal == Terminal.COMBINE ? Collections.singletonList(0) : INPUT;
            CountingExecutor executor = new CountingExecutor();
            ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
            if (stage == Failure.DEADLINE) {
                timer.shutdown();
            }
            AtomicInteger calls = new AtomicInteger();
            AtomicInteger registered = new AtomicInteger();
            SettableFuture<Void> source = SettableFuture.create();
            Exception failure = new Exception(stage.name());
            SimpleForwardingListenableFuture<Void> tracking = new SimpleForwardingListenableFuture<Void>(source) {
                @Override
                public void addListener(Runnable listener, Executor listenerExecutor) {
                    registered.incrementAndGet();
                    super.addListener(listener, listenerExecutor);
                    if (stage == Failure.REGISTRATION) {
                        PreparedStates.throwUnchecked(failure);
                    }
                }
            };
            List<ExecutionPhaseHintFuture<?>> prepared = new ArrayList<>();
            List<ResolvedBindings> grants = new ArrayList<>();
            try (ParRuntime runtime = ParRuntime.builder()
                            .register(ID, executor)
                            .timeoutScheduler(timer)
                            .build();
                    AutoCloseable ignored = PreparedStates.capturePreparations(
                            prepared, grants, stage == Failure.PREPARATION ? failure : null)) {
                Par par = runtime.par(ID);
                MappedBatch<Integer> mapped = par.batch("rollback", LIMIT)
                        .parallelism(1)
                        .cancelOn(tracking)
                        .binding(KEY, "bound")
                        .revokeBindingsOnClose()
                        .map(inputs, i -> calls.incrementAndGet());
                String input = stage.name();
                if (stage == Failure.DEADLINE) {
                    assertThrows(RejectedExecutionException.class, () -> terminal.run(par, mapped, calls), input);
                } else {
                    assertSame(
                            failure,
                            assertThrows(Exception.class, () -> terminal.run(par, mapped, calls), input),
                            input);
                }
                assertEquals(stage == Failure.PREPARATION ? 0 : 1, registered.get(), input);
                assertEquals(
                        stage == Failure.PREPARATION ? 1 : inputs.size() + (terminal == Terminal.COMBINE ? 1 : 0),
                        prepared.size(),
                        input);
                assertTrue(prepared.stream().allMatch(ExecutionPhaseHintFuture::isCancelled), input);
                for (ResolvedBindings grant : grants) {
                    assertThrows(IllegalStateException.class, () -> grant.find(KEY), input);
                }
                assertFalse(source.isDone(), input);
                runtime.close();
                assertTrue(runtime.awaitQuiescence(Duration.ZERO), input);
                source.set(null);
                prepared.forEach(Runnable::run);
                assertEquals(0, calls.get(), input);
                assertEquals(0, executor.handoffs, input);
            } finally {
                executor.shutdownNow();
                timer.shutdownNow();
            }
        }
    }
}
