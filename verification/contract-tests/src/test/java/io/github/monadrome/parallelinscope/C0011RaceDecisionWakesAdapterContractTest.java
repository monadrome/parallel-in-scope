package io.github.monadrome.parallelinscope;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Tag("C-0011")
class C0011RaceDecisionWakesAdapterContractTest {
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
    void raceDecisionWakesAdapter() throws Exception {
        CountDownLatch waiting = new CountDownLatch(1);
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        BatchRaceResult<String> result = par.raceK(
                1,
                Arrays.asList(0, 1),
                index -> {
                    if (index == 0) {
                        waiting.countDown();
                        try {
                            Checkpoints.checkAwait(new CountDownLatch(1));
                            return "loser";
                        } catch (RuntimeException exception) {
                            thrown.set(exception);
                            throw exception;
                        }
                    }
                    await(waiting);
                    return "winner";
                },
                options("race-adapter", Duration.ofSeconds(5)));
        assertThat(thrown.get()).isInstanceOf(LeanCancellationException.class);
        assertCancelled(result.results().get(0), CancellationReason.Kind.QUORUM_REACHED);
        assertThat(result.winnerIndices()).containsExactly(1);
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
