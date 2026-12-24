package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0133")
class C0133FrozenSingleMemberExitContractTest {
    private ExecutorService pool;
    private ParRuntime runtime;
    private Par par;
    private boolean runtimeClosed;

    @BeforeEach
    void setUp() {
        pool = Executors.newFixedThreadPool(4);
        ParId id = ParId.of("contract");
        runtime = ParRuntime.builder().register(id, pool).build();
        par = runtime.par(id);
    }

    @AfterEach
    void tearDown() {
        try {
            closeRuntime();
        } finally {
            pool.shutdownNow();
        }
    }

    // CONTRACT-TDD-006
    @Test
    void lateObservationDoesNotAlterFrozenExitAccounting() throws Exception {
        SettableFuture<Void> cancel = SettableFuture.create();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        TaskKey<String> worker = TaskKey.named("worker");
        TaskGroupResult<Void> result;

        try {
            result = runtime.group("lateObservation", Duration.ofSeconds(30))
                    .closeGrace(Duration.ZERO)
                    .cancelOn(cancel)
                    .par(worker, par, () -> {
                        entered.countDown();
                        cancel.set(null);
                        boolean unused = Uninterruptibles.awaitUninterruptibly(release, 30, TimeUnit.SECONDS);
                        return "held";
                    })
                    .runAll();

            assertEquals(0, entered.getCount());
            assertLateSnapshot(result);
        } finally {
            release.countDown();
        }

        closeRuntime();
        assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(10)));
        assertLateSnapshot(result);
    }

    private void assertLateSnapshot(TaskGroupResult<Void> result) {
        assertEquals(
                CancellationReason.Kind.CANCELLED_BY_CALLER,
                result.termination().cancellationReason().kind());
        assertNull(result.failedTaskName());

        ImmediateResult<?> worker = result.results().get("worker");
        assertNotNull(worker);
        assertEquals(TaskTermination.Kind.CANCELLED, worker.termination().kind());
        assertEquals(
                CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                worker.cancellationReason().kind());

        assertFalse(result.members().containsKey("worker"));
        assertEquals(Integer.valueOf(1), result.unexitedExecutions().get("worker"));
        assertEquals(1, result.unexitedExecutions().size());
        assertFalse(result.executionExitConfirmed());
    }

    private void closeRuntime() {
        if (!runtimeClosed) {
            runtimeClosed = true;
            runtime.close();
        }
    }
}
