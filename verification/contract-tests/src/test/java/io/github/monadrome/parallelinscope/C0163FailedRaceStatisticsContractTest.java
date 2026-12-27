package io.github.monadrome.parallelinscope;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.util.concurrent.Uninterruptibles;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0163")
class C0163FailedRaceStatisticsContractTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final ParId ID = ParId.of("workers");
    private final ExecutorService workers = Executors.newFixedThreadPool(2);
    private final ExecutorService callers = Executors.newSingleThreadExecutor();
    private final ParRuntime runtime = ParRuntime.builder()
            .register(ID, workers)
            .defaultPar(ID)
            .recordStats()
            .build();
    private final Par par = runtime.defaultPar();
    private final CountDownLatch release = new CountDownLatch(1);

    private static void await(CountDownLatch latch) {
        assertTrue(
                Uninterruptibles.awaitUninterruptibly(latch, 15, TimeUnit.SECONDS),
                "Timed out waiting for test coordination");
    }

    private static <T> T get(Future<T> future) throws Exception {
        return future.get(5, TimeUnit.SECONDS);
    }

    @AfterEach
    void cleanUp() throws InterruptedException {
        release.countDown();
        try {
            runtime.close();
        } finally {
            callers.shutdownNow();
            workers.shutdownNow();
            assertTrue(callers.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    // CONTRACT-TDD-008
    @Test
    void decidingFailureMakesTwoOfTwoImpossible() throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        Future<?> call = callers.submit(() -> par.batch("miss", TIMEOUT)
                .parallelism(2)
                .closeGrace(Duration.ZERO)
                .map(Arrays.asList(0, 1), position -> {
                    if (position == 0) {
                        held.countDown();
                        await(release);
                        return position;
                    }
                    await(held);
                    throw new IllegalArgumentException("deciding miss");
                })
                .raceK(2));
        assertNotNull(get(call));
        ParRuntimeStats.Counts counts = runtime.stats().scope("miss", ParRuntimeStats.Kind.RACE);
        assertEquals(1L, counts.unconfirmed().failed(FailureCause.Kind.USER_CODE_FAILURE));
        assertEquals(1L, counts.tasks().failed(FailureCause.Kind.USER_CODE_FAILURE));
        assertEquals(1L, counts.tasks().cancelled());
        release.countDown();
        runtime.close();
        assertTrue(runtime.awaitQuiescence(WAIT));
        assertEquals(1L, counts.unconfirmed().failed());
        assertEquals(0L, counts.tasks().successful());
    }
}
