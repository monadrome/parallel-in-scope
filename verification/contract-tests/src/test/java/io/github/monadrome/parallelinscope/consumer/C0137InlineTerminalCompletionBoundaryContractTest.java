package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("C-0137")
class C0137InlineTerminalCompletionBoundaryContractTest {
    private static final class Inline extends AbstractExecutorService {
        private final ExecutorService direct = MoreExecutors.newDirectExecutorService();
        private final Consumer<Runnable> dispatch;

        Inline(Consumer<Runnable> dispatch) {
            this.dispatch = dispatch;
        }

        @Override
        public void execute(Runnable command) {
            direct.execute(() -> dispatch.accept(command));
        }

        @Override
        public void shutdown() {
            direct.shutdown();
        }

        @Override
        public List<Runnable> shutdownNow() {
            return direct.shutdownNow();
        }

        @Override
        public boolean isShutdown() {
            return direct.isShutdown();
        }

        @Override
        public boolean isTerminated() {
            return direct.isTerminated();
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
            return direct.awaitTermination(timeout, unit);
        }
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void completedCommandWinsBeforeHandoffReturns(JoinPolicy policy) {
        ParId mapId = ParId.of("map");
        ParId endId = ParId.of("end");
        SettableFuture<String> signal = SettableFuture.create();
        AtomicReference<Runnable> held = new AtomicReference<>();
        AtomicInteger mapped = new AtomicInteger();
        AtomicInteger handoffs = new AtomicInteger();
        AtomicInteger entries = new AtomicInteger();
        AtomicInteger readyAtHandoff = new AtomicInteger(-1);
        AtomicBoolean completedByTest = new AtomicBoolean();
        Inline maps = new Inline(command -> {
            Runnable first = held.getAndSet(command);
            if (first != null) {
                held.set(null);
                command.run();
                first.run();
            }
        });
        Inline terminal = new Inline(command -> {
            handoffs.incrementAndGet();
            readyAtHandoff.set(mapped.get());
            command.run();
            completedByTest.set(signal.set("after command"));
        });
        try (ParRuntime runtime = ParRuntime.builder()
                .register(mapId, maps)
                .register(endId, terminal)
                .build()) {
            Par par = runtime.par(mapId);
            BatchOptions options = BatchOptions.timeout("inline", Duration.ofSeconds(10))
                    .parallelism(2)
                    .joinPolicy(policy)
                    .cancelOn(signal);
            List<String> expected = Arrays.asList("left", null);
            BatchCombinedResult<String, String> result = par.mapAndCombine(
                    List.of(1, 2),
                    i -> {
                        mapped.incrementAndGet();
                        return i == 1 ? "left" : null;
                    },
                    options,
                    runtime.par(endId),
                    values -> {
                        entries.incrementAndGet();
                        return expected.equals(values) ? "ordered" : "wrong input";
                    });
            assertEquals(2, readyAtHandoff.get());
            assertEquals(1, handoffs.get());
            assertEquals(1, entries.get());
            assertTrue(completedByTest.get());
            assertEquals(ScopeTermination.Kind.SUCCESS, result.termination().kind());
            assertEquals(
                    ScopeTermination.Kind.SUCCESS,
                    result.batchResult().termination().kind());
            assertSame(result, result.orThrow());
            assertEquals(expected, result.batchResult().valuesOrThrow());
            assertEquals("ordered", result.terminalValueOrThrow());
            assertEquals("ordered", result.terminalResult().termination().value());
            if (result.terminal() != null) {
                assertTrue(result.terminal().successful());
                assertEquals("ordered", result.terminal().result());
            }

            BatchCombinedResult<Integer, Integer> next = par.mapAndCombine(
                    List.of(1, 2),
                    i -> {
                        mapped.incrementAndGet();
                        return i;
                    },
                    options,
                    runtime.par(endId),
                    values -> entries.incrementAndGet());
            assertEquals(2, mapped.get());
            assertEquals(1, handoffs.get());
            assertEquals(1, entries.get());
            assertEquals(ScopeTermination.Kind.CANCELLED, next.termination().kind());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    next.termination().cancellationReason().kind());
            assertEquals(2, next.batchResult().results().size());
            next.batchResult().results().forEach(item -> {
                assertEquals(TaskTermination.Kind.CANCELLED, item.termination().kind());
                assertEquals(
                        CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                        item.cancellationReason().kind());
            });
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                    next.terminalResult().cancellationReason().kind());
            assertThrows(CancellationException.class, next::orThrow);
            assertThrows(CancellationException.class, next::terminalValueOrThrow);
            assertFalse(signal.isCancelled());
            assertTrue(result.termination().successful());
            assertEquals("ordered", result.terminalValueOrThrow());
        } finally {
            held.set(null);
            terminal.shutdownNow();
            maps.shutdownNow();
        }
    }
}
