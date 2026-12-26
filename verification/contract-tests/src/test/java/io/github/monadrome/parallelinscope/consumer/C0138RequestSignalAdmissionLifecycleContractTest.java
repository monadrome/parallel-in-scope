package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskExitObservation;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("C-0138")
class C0138RequestSignalAdmissionLifecycleContractTest {
    private enum Completion {
        VALUE,
        FAILURE,
        CANCEL
    }

    static Stream<Arguments> requests() {
        return Stream.of(JoinPolicy.values())
                .flatMap(policy -> Stream.of(Completion.values())
                        .flatMap(mode ->
                                Stream.of(Arguments.of(policy, mode, false), Arguments.of(policy, mode, true))));
    }

    private static void checkCancelled(ImmediateResult<Integer> item, TaskExitObservation<Integer> observation) {
        assertEquals(TaskTermination.Kind.CANCELLED, item.termination().kind());
        assertEquals(
                CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                item.cancellationReason().kind());
        if (observation != null) {
            assertEquals(
                    TaskTermination.Kind.CANCELLED, observation.termination().kind());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                    observation.termination().cancellationReason().kind());
        }
    }

    private static void checkScope(BatchCombinedResult<Integer, Integer> result) {
        assertEquals(ScopeTermination.Kind.CANCELLED, result.termination().kind());
        assertEquals(
                CancellationReason.Kind.CANCELLED_BY_CALLER,
                result.termination().cancellationReason().kind());
        assertEquals(
                ScopeTermination.Kind.CANCELLED,
                result.batchResult().termination().kind());
        assertEquals(
                CancellationReason.Kind.CANCELLED_BY_CALLER,
                result.batchResult().termination().cancellationReason().kind());
        checkCancelled(result.terminalResult(), result.terminal());
        assertThrows(CancellationException.class, result::orThrow);
        assertThrows(CancellationException.class, result::terminalValueOrThrow);
    }

    @ParameterizedTest
    @MethodSource("requests")
    void signalBelongsToCallerAcrossAdmissions(JoinPolicy policy, Completion mode, boolean inTerminal)
            throws InterruptedException {
        SettableFuture<Integer> signal = SettableFuture.create();
        AtomicBoolean aborted = new AtomicBoolean();
        AtomicBoolean completedByTest = new AtomicBoolean();
        AtomicInteger handoffs = new AtomicInteger();
        AtomicInteger entries = new AtomicInteger();
        AtomicInteger mappings = new AtomicInteger();
        Runnable finish = () -> {
            switch (mode) {
                case VALUE:
                    completedByTest.set(signal.set(1));
                    break;
                case FAILURE:
                    completedByTest.set(signal.setException(new IllegalStateException("request")));
                    break;
                case CANCEL:
                    completedByTest.set(signal.cancel(false));
                    break;
            }
        };
        ParId mapId = ParId.of("map");
        ParId endId = ParId.of("end");
        ExecutorService maps = MoreExecutors.newDirectExecutorService();
        ThreadPoolExecutor terminal =
                new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<Runnable>()) {
                    @Override
                    public void execute(Runnable command) {
                        handoffs.incrementAndGet();
                        super.execute(command);
                    }
                };
        try (ParRuntime runtime = ParRuntime.builder()
                .register(mapId, maps)
                .register(endId, terminal)
                .build()) {
            Par par = runtime.par(mapId);
            Par end = runtime.par(endId);
            BatchOptions options = BatchOptions.timeout("request", Duration.ofSeconds(10))
                    .parallelism(1)
                    .joinPolicy(policy)
                    .cancelOn(signal);
            BatchCombinedResult<Integer, Integer> prior = par.batch(options)
                    .map(List.of(3), i -> i)
                    .combine(end, values -> values.get(0))
                    .runAll();
            assertEquals(Integer.valueOf(3), prior.terminalValueOrThrow());
            assertFalse(signal.isDone());
            assertEquals(1, handoffs.get());

            BatchCombinedResult<Integer, Integer> active = par.batch(options)
                    .map(List.of(4), i -> {
                        mappings.incrementAndGet();
                        if (inTerminal) {
                            return i;
                        }
                        try (Checkpoints.Registration registration =
                                Checkpoints.onCancellation(() -> aborted.set(true))) {
                            finish.run();
                            return aborted.get() ? -1 : i;
                        }
                    })
                    .combine(end, values -> {
                        entries.incrementAndGet();
                        if (inTerminal) {
                            try (Checkpoints.Registration registration =
                                    Checkpoints.onCancellation(() -> aborted.set(true))) {
                                finish.run();
                                throw new IllegalStateException("after request cancellation");
                            }
                        }
                        return values.get(0);
                    })
                    .runAll();
            assertTrue(completedByTest.get());
            assertTrue(aborted.get());
            assertEquals(mode == Completion.CANCEL, signal.isCancelled());
            assertEquals(1, mappings.get());
            assertEquals(inTerminal ? 2 : 1, handoffs.get());
            assertEquals(inTerminal ? 1 : 0, entries.get());
            checkScope(active);
            if (inTerminal) {
                assertEquals(List.of(4), active.batchResult().valuesOrThrow());
            } else {
                checkCancelled(
                        active.batchResult().results().get(0),
                        active.batchResult().completions().get(0));
                assertThrows(CancellationException.class, active.batchResult()::valuesOrThrow);
            }

            BatchCombinedResult<Integer, Integer> next = par.batch(options)
                    .map(List.of(5), i -> {
                        mappings.incrementAndGet();
                        return i;
                    })
                    .combine(end, values -> entries.incrementAndGet())
                    .runAll();
            checkScope(next);
            checkCancelled(
                    next.batchResult().results().get(0),
                    next.batchResult().completions().get(0));
            assertEquals(1, mappings.get());
            assertEquals(inTerminal ? 2 : 1, handoffs.get());
            assertEquals(inTerminal ? 1 : 0, entries.get());
            assertTrue(prior.termination().successful());
            assertEquals(Integer.valueOf(3), prior.terminalValueOrThrow());
        } finally {
            terminal.shutdownNow();
            maps.shutdownNow();
            assertTrue(terminal.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
