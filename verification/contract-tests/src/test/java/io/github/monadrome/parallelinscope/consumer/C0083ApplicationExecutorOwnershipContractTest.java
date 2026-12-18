package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.time.Duration;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0083")
class C0083ApplicationExecutorOwnershipContractTest {

    // JUnit also shuts down the pools if interruption cuts short an explicit cleanup wait.
    @AutoClose("shutdownNow")
    private ThreadPoolExecutor applicationPool;

    // CONTRACT-TDD-004 C-04
    @Test
    public void candidate004closingRuntimeLeavesApplicationPoolOpen() throws Exception {
        applicationPool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<Runnable>());
        ParRuntime runtime = null;

        try {
            ParId id = ParId.of("application-owned");
            runtime = ParRuntime.builder()
                    .register(id, applicationPool)
                    .defaultPar(id)
                    .build();

            runtime.close();

            assertTrue(runtime.closed());
            assertFalse(applicationPool.isShutdown());
            Future<Integer> applicationWork = applicationPool.submit(() -> 11);
            assertEquals(Integer.valueOf(11), applicationWork.get(5, TimeUnit.SECONDS));
            assertFalse(applicationPool.isShutdown());
        } finally {
            if (runtime != null) {
                runtime.close();
                runtime.awaitQuiescence(Duration.ofSeconds(5));
            }
            applicationPool.shutdownNow();
            applicationPool.awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
