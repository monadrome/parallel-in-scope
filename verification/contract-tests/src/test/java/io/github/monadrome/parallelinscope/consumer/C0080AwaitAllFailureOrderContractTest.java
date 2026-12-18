package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0080")
class C0080AwaitAllFailureOrderContractTest {

    @Test
    void failedBatchUsesInputOrderWhenSecondInputFinishesFirst() throws InterruptedException {
        RuntimeException firstFailure = new IllegalStateException("input 0 failed");
        RuntimeException secondFailure = new IllegalArgumentException("input 1 failed");
        CountDownLatch secondCommandExited = new CountDownLatch(1);
        ThreadLocal<Boolean> ranSecondInput = new ThreadLocal<>();

        ThreadPoolExecutor workers =
                new ThreadPoolExecutor(
                        2, 2, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<Runnable>(), runnable -> {
                            Thread worker = new Thread(runnable, "c101-worker");
                            worker.setDaemon(true);
                            return worker;
                        }) {
                    // Release input 0 only after the executor command for input 1 has settled.
                    @Override
                    public void execute(Runnable command) {
                        super.execute(() -> {
                            try {
                                command.run();
                            } finally {
                                boolean ranSecond = Boolean.TRUE.equals(ranSecondInput.get());
                                ranSecondInput.remove();
                                if (ranSecond) {
                                    secondCommandExited.countDown();
                                }
                            }
                        });
                    }
                };

        try {
            ParId id = ParId.of("c101-workers");
            BatchOptions options = BatchOptions.timeout("c101-batch", Duration.ofSeconds(30))
                    .parallelism(2)
                    .joinPolicy(JoinPolicy.AWAIT_ALL);

            TaskBatchResult<Void> batch = assertTimeoutPreemptively(Duration.ofSeconds(45), () -> {
                try (ParRuntime runtime =
                        ParRuntime.builder().register(id, workers).build()) {
                    return runtime.par(id)
                            .<Integer, Void>map(
                                    Arrays.asList(0, 1),
                                    input -> {
                                        if (input == 1) {
                                            ranSecondInput.set(Boolean.TRUE);
                                            throw secondFailure;
                                        }

                                        try {
                                            if (!secondCommandExited.await(15, TimeUnit.SECONDS)) {
                                                throw new IllegalStateException(
                                                        "Timed out waiting for input 1's executor command to exit");
                                            }
                                        } catch (InterruptedException interrupted) {
                                            Thread.currentThread().interrupt();
                                            throw new IllegalStateException(
                                                    "Interrupted while waiting for input 1's executor command",
                                                    interrupted);
                                        }
                                        throw firstFailure;
                                    },
                                    options);
                }
            });

            List<ImmediateResult<Void>> results = batch.results();
            assertEquals(2, results.size());
            assertEquals(
                    TaskTermination.Kind.FAILED, results.get(0).termination().kind());
            assertEquals(
                    TaskTermination.Kind.FAILED, results.get(1).termination().kind());
            assertSame(firstFailure, results.get(0).failure());
            assertSame(secondFailure, results.get(1).failure());
            assertSame(firstFailure, assertThrows(RuntimeException.class, batch::orThrow));
            assertSame(firstFailure, assertThrows(RuntimeException.class, batch::valuesOrThrow));
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS), "The caller-owned worker pool did not terminate");
        }
    }
}
