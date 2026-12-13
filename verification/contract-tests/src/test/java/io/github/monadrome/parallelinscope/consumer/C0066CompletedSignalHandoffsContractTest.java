package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Every completed signal stops the batch before its first handoff and retains its outcome. */
@Tag("C-0066")
class C0066CompletedSignalHandoffsContractTest extends InlineHandoffFixture {

    @Test
    void wc01CompletedSignalsCancelMapBeforeAnyExecutorHandoff() throws Exception {
        Object token = new Object();
        Exception failure = new Exception("signal failed");
        SettableFuture<Object> success = SettableFuture.create();
        SettableFuture<Object> failed = SettableFuture.create();
        SettableFuture<Object> cancelled = SettableFuture.create();
        success.set(token);
        failed.setException(failure);
        cancelled.cancel(false);

        for (SettableFuture<Object> signal : Arrays.asList(success, failed, cancelled)) {
            Probe executor = new Probe(false);
            List<Integer> entries = new CopyOnWriteArrayList<>();
            try (ParRuntime rt = runtime(executor)) {
                TaskBatchResult<Integer> result = rt.defaultPar()
                        .map(
                                INPUT,
                                value -> {
                                    entries.add(value);
                                    return value;
                                },
                                options("completed-signal", 2).cancelOn(signal));

                assertEquals(
                        ScopeTermination.Kind.CANCELLED, result.termination().kind());
                assertEquals(
                        CancellationReason.Kind.CANCELLED_BY_CALLER,
                        result.termination().cancellationReason().kind());
                assertTrue(executor.handoffs.isEmpty(), "executor received a command");
                assertTrue(entries.isEmpty(), "mapper entered");
            } finally {
                executor.shutdownNow();
            }
        }

        assertSame(token, success.get(0, TimeUnit.SECONDS));
        ExecutionException observed = assertThrows(ExecutionException.class, () -> failed.get(0, TimeUnit.SECONDS));
        assertSame(failure, observed.getCause());
        assertTrue(cancelled.isCancelled());
    }
}

/** Records executor handoffs and optionally holds the first command for later dispatch. */
abstract class InlineHandoffFixture {
    static final List<Integer> INPUT = Arrays.asList(0, 1, 2, 3);

    // AbstractExecutorService routes submit through execute, so both public
    // submission paths encounter the same recording point.
    static final class Probe extends java.util.concurrent.AbstractExecutorService {
        private final ExecutorService direct = MoreExecutors.newDirectExecutorService();
        final List<Thread> handoffs = new CopyOnWriteArrayList<>();
        final AtomicReference<Runnable> held = new AtomicReference<>();
        private final boolean holdFirst;

        Probe(boolean holdFirst) {
            this.holdFirst = holdFirst;
        }

        @Override
        public void execute(Runnable command) {
            handoffs.add(Thread.currentThread());
            if (holdFirst && held.compareAndSet(null, command)) {
                return;
            }
            direct.execute(command);
        }

        @Override
        public void shutdown() {
            direct.shutdown();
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
        public List<Runnable> shutdownNow() {
            Runnable pending = held.getAndSet(null);
            direct.shutdownNow();
            return pending == null ? Collections.emptyList() : Collections.singletonList(pending);
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
            return direct.awaitTermination(timeout, unit);
        }
    }

    static ParRuntime runtime(Probe executor) {
        ParId id = ParId.of("elements");
        return ParRuntime.builder().register(id, executor).defaultPar(id).build();
    }

    static BatchOptions options(String name, int parallelism) {
        return BatchOptions.timeout(name, Duration.ofMinutes(1))
                .parallelism(parallelism)
                .rejectEnqueue(false);
    }
}
