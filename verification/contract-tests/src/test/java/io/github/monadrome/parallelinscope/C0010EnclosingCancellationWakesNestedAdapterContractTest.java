package io.github.monadrome.parallelinscope;

import static java.util.Collections.singleton;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Tag("C-0010")
class C0010EnclosingCancellationWakesNestedAdapterContractTest {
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
    void enclosingCancellationWakesNestedAdapter() throws Exception {
        CountDownLatch nestedWaiting = new CountDownLatch(1);
        AtomicReference<TaskBatchResult<Object>> nestedResult = new AtomicReference<>();
        AtomicReference<Throwable> nestedThrown = new AtomicReference<>();
        TaskBatchResult<Object> outer = par.map(
                Arrays.asList(0, 1),
                index -> {
                    if (index == 0) {
                        TaskBatchResult<Object> nested = par.map(
                                singleton(1),
                                ignored -> {
                                    nestedWaiting.countDown();
                                    try {
                                        Checkpoints.checkTake(new LinkedBlockingQueue<>());
                                        return null;
                                    } catch (RuntimeException exception) {
                                        nestedThrown.set(exception);
                                        throw exception;
                                    }
                                },
                                BatchOptions.inheritTimeout("nested").closeGrace(Duration.ofSeconds(5)));
                        nestedResult.set(nested);
                        return null;
                    }
                    await(nestedWaiting);
                    throw new IllegalStateException("outer failure");
                },
                options("outer-failure", Duration.ofSeconds(5)));
        assertThat(nestedThrown.get()).isInstanceOf(LeanCancellationException.class);
        assertCancelled(nestedResult.get().results().get(0), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        assertCancelled(outer.results().get(0), CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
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
