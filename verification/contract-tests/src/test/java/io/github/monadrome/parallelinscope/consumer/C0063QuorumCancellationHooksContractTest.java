package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Quorum runs both live loser callbacks, including a throwing callback, and disarms the others. */
@Tag("C-0063")
class C0063QuorumCancellationHooksContractTest extends RaceAndBatchFixture {

    @Test
    void rc04QuorumRunsLiveLoserHooksAndDisarmsClosedAndSuccessfulHooks() {
        withPar(par -> {
            CountDownLatch registered = new CountDownLatch(1);
            CountDownLatch released = new CountDownLatch(2);
            AtomicInteger live = new AtomicInteger();
            AtomicInteger throwing = new AtomicInteger();
            AtomicInteger disarmed = new AtomicInteger();
            SettableFuture<Void> source = SettableFuture.create();
            try {
                BatchRaceResult<Integer> race = par.raceK(
                        1,
                        Arrays.asList(0, 1),
                        pos -> {
                            try {
                                if (pos == 1) {
                                    if (!registered.await(5, TimeUnit.SECONDS)) {
                                        throw new IllegalStateException("loser did not register");
                                    }
                                    Checkpoints.onCancellation(disarmed::incrementAndGet);
                                    return pos;
                                }
                                Checkpoints.Registration closed = Checkpoints.onCancellation(disarmed::incrementAndGet);
                                closed.close();
                                closed.close();
                                Checkpoints.onCancellation(() -> {
                                    throwing.incrementAndGet();
                                    released.countDown();
                                    throw new IllegalStateException("hook failure");
                                });
                                Checkpoints.onCancellation(() -> {
                                    live.incrementAndGet();
                                    released.countDown();
                                });
                                registered.countDown();
                                if (!com.google.common.util.concurrent.Uninterruptibles.awaitUninterruptibly(
                                        released, 10, TimeUnit.SECONDS)) {
                                    throw new IllegalStateException("loser was never released");
                                }
                                return pos;
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                return pos;
                            }
                        },
                        options(2).cancelOn(source));

                assertEquals(Collections.singletonList(1), race.winnerValuesOrThrow());
                assertEquals(
                        CancellationReason.Kind.QUORUM_REACHED,
                        race.results().get(0).cancellationReason().kind());
                assertFalse(source.isDone());
                source.set(null);
                assertEquals(1, live.get());
                assertEquals(1, throwing.get());
                assertEquals(0, disarmed.get());
            } finally {
                released.countDown();
                released.countDown();
                source.cancel(false);
            }
        });
    }
}
