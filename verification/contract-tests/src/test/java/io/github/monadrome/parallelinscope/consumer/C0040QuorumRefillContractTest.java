package io.github.monadrome.parallelinscope.consumer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Winner values follow the reported acceptance order. Quorum interrupts running losers and prevents
 * entry for any remaining work held until return.
 */
@Tag("C-0040")
class C0040QuorumRefillContractTest extends ExecutionContextFixture {

    @Test
    void quorumCancelsRunningLosersAndStopsRefill() throws Exception {
        ExecutorService racers = pool(3);
        SettableFuture<Void> returned = SettableFuture.create();
        AtomicInteger handoffs = new AtomicInteger();
        ExecutorService gated = intercept(command -> {
            if (handoffs.incrementAndGet() == 6) {
                returned.addListener(command, direct);
            } else {
                racers.execute(command);
            }
        });
        CountDownLatch loserEntered = new CountDownLatch(1);
        CountDownLatch secondRefill = new CountDownLatch(1);
        CountDownLatch emergencyRelease = new CountDownLatch(1);
        List<Integer> interrupted = new CopyOnWriteArrayList<>();
        List<String> entered = new CopyOnWriteArrayList<>();
        IllegalStateException miss = new IllegalStateException("candidate");
        context.set(new StringBuilder("race"));
        try (ParRuntime rt = runtime(gated, direct)) {
            var result = rt.defaultPar()
                    .raceK(
                            2,
                            List.of(0, 1, 2, 3, 4, 5),
                            i -> {
                                String value = stamp(i);
                                entered.add(value);
                                if (i == 0 || i == 4) {
                                    (i == 0 ? loserEntered : secondRefill).countDown();
                                    try {
                                        emergencyRelease.await(WAIT, SECONDS);
                                    } catch (InterruptedException expected) {
                                        interrupted.add(i);
                                        Thread.currentThread().interrupt();
                                    }
                                } else if (i == 1) {
                                    await(secondRefill, "first success admitted a successor");
                                } else if (i == 2) {
                                    await(loserEntered, "running loser entered");
                                    throw miss;
                                } else if (i == 3) {
                                    return null;
                                }
                                return value;
                            },
                            options(3));
            returned.set(null);
            assertThat(result.termination().successful()).isTrue();
            assertThat(result.winnerIndices()).containsExactlyInAnyOrder(3, 1);
            if (result.winnerIndices().get(0) == 3) {
                assertThat(result.winnerValuesOrThrow()).containsExactly(null, "race1");
            } else {
                assertThat(result.winnerValuesOrThrow()).containsExactly("race1", null);
            }
            assertThat(result.executionExitConfirmed()).isTrue();
            assertThat(result.unexitedExecutions()).isEmpty();
            racers.shutdown();
            assertThat(racers.awaitTermination(WAIT, SECONDS)).isTrue();
            assertThat(interrupted).containsExactlyInAnyOrder(0, 4);
            assertThat(entered).containsExactlyInAnyOrder("race0", "race1", "race2", "race3", "race4");
            assertThat(context.get().toString()).isEqualTo("race");
            assertThat(result.results()).hasSize(6);
            assertThat(result.completions()).hasSize(6);
            for (int i = 0; i < 6; i++) {
                var exit = result.completions().get(i);
                assertThat(exit.taskIndex()).isEqualTo(i);
                assertThat(exit.termination().kind())
                        .isEqualTo(result.results().get(i).termination().kind());
            }
            userFailure(result.results().get(2), result.completions().get(2), miss);
            assertThat(result.completions().get(3).successful()).isTrue();
            assertThat(result.completions().get(3).result()).isNull();
            assertThat(result.completions().get(1).result()).isEqualTo("race1");
            for (int i : List.of(0, 4, 5)) {
                cancelled(result.results().get(i), CancellationReason.Kind.QUORUM_REACHED);
                assertThat(result.completions()
                                .get(i)
                                .termination()
                                .cancellationReason()
                                .kind())
                        .isEqualTo(CancellationReason.Kind.QUORUM_REACHED);
            }
            neverStarted(result.completions().get(5));
        } finally {
            returned.set(null);
            emergencyRelease.countDown();
            racers.shutdownNow();
            assertThat(racers.awaitTermination(WAIT, SECONDS)).isTrue();
        }
    }
}
