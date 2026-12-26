package io.github.monadrome.parallelinscope;

import static java.util.Arrays.asList;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.util.concurrent.Uninterruptibles;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Tag("C-0012")
class C0012FailFastClosesAbortOnSiblingThreadContractTest {
    private ExecutorService executor;
    private ParRuntime runtime;
    private Par par;

    @BeforeEach
    void createRuntime() {
        executor = Executors.newFixedThreadPool(6);
        runtime = ParRuntime.builder().register(ParId.of("contract"), executor).build();
        par = runtime.par(ParId.of("contract"));
    }

    @AfterEach
    void closeRuntimeAndExecutor() {
        try {
            if (runtime != null) {
                runtime.close();
            }
        } finally {
            if (executor != null) {
                executor.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(60)
    void failFastClosesAbortOnSiblingThread() throws Exception {
        CountDownLatch registered = new CountDownLatch(1);
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        AtomicInteger closes = new AtomicInteger();
        AtomicReference<Thread> closingThread = new AtomicReference<>();
        AtomicReference<Thread> failingThread = new AtomicReference<>();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        Future<TaskBatchResult<Object>> call =
                caller.submit(() -> par.batch(options("abort-fail-fast", Duration.ofSeconds(30)))
                        .map(asList(0, 1), index -> {
                            if (index == 0) {
                                try (Checkpoints.Registration ignored = Checkpoints.onCancellation(() -> {
                                    closes.incrementAndGet();
                                    closingThread.set(Thread.currentThread());
                                    blocked.countDown();
                                    closed.countDown();
                                })) {
                                    registered.countDown();
                                    Uninterruptibles.awaitUninterruptibly(blocked);
                                    return null;
                                } finally {
                                    blocked.countDown();
                                }
                            }
                            failingThread.set(Thread.currentThread());
                            await(registered);
                            throw new IllegalStateException("failure");
                        })
                        .runAll());
        TaskBatchResult<Object> result;
        try {
            await(registered);
            result = call.get(2, SECONDS);
        } finally {
            blocked.countDown();
            caller.shutdownNow();
            assertThat(caller.awaitTermination(10, SECONDS))
                    .as("caller executor termination")
                    .isTrue();
        }
        await(closed);
        assertThat(closes.get()).isEqualTo(1);
        assertThat(closingThread.get()).isSameAs(failingThread.get());
        assertCancelled(result.results().get(0), CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
    }

    private static BatchOptions options(String name, Duration timeout) {
        return BatchOptions.timeout(name, timeout).closeGrace(Duration.ofSeconds(5));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, SECONDS)).as("coordination latch").isTrue();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    private static void assertCancelled(ImmediateResult<?> result, CancellationReason.Kind reason) {
        assertThat(result.termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
        assertThat(result.cancellationReason()).isNotNull();
        assertThat(result.cancellationReason().kind()).isEqualTo(reason);
    }
}
