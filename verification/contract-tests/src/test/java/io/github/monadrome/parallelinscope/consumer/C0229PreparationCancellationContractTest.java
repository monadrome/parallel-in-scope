// CONTRACT-TDD-005 | C-04 | A request completed during preparation precedes handoff.
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.AbstractList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0229")
class C0229PreparationCancellationContractTest {
    @Test
    void failedSignalDuringInputCopyPreventsFirstSubmission() throws Exception {
        AtomicInteger handoffs = new AtomicInteger();
        AtomicInteger calls = new AtomicInteger();
        ThreadPoolExecutor executor =
                new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<Runnable>()) {
                    @Override
                    public void execute(Runnable command) {
                        handoffs.incrementAndGet();
                        super.execute(command);
                    }
                };
        SettableFuture<Void> signal = SettableFuture.create();
        RuntimeException request = new RuntimeException("request");
        List<Integer> inputs = new AbstractList<Integer>() {
            @Override
            public int size() {
                return 1;
            }

            @Override
            public Integer get(int index) {
                if (index != 0) {
                    throw new IndexOutOfBoundsException();
                }
                signal.setException(request);
                return 7;
            }
        };
        ParId id = ParId.of("worker");

        try (ParRuntime runtime = ParRuntime.builder().register(id, executor).build()) {
            TaskBatchResult<Integer> result = runtime.par(id)
                    .batch("copy", Duration.ofSeconds(10))
                    .cancelOn(signal)
                    .map(inputs, value -> {
                        calls.incrementAndGet();
                        return value;
                    })
                    .runAll();

            assertTrue(signal.isDone());
            ExecutionException failure = assertThrows(ExecutionException.class, () -> signal.get(1, TimeUnit.SECONDS));
            assertSame(request, failure.getCause());
            assertEquals(0, handoffs.get());
            assertEquals(0, calls.get());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    result.termination().cancellationReason().kind());
            assertEquals(1, result.results().size());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                    result.results().get(0).cancellationReason().kind());
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
