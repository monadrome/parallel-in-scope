package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_CALLER;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0211")
class C0211RefusedExitAfterRequestContractTest extends DeadlineScopeFixture {
    @Test
    void anAdoptedSourceRefusingCancellationKeepsDrainOpenAndTheReturnedResultFrozen() throws Exception {
        SettableFuture<Integer> origin = SettableFuture.create();
        AtomicBoolean interrupted = new AtomicBoolean();
        SimpleForwardingListenableFuture<Integer> stubborn = new SimpleForwardingListenableFuture<Integer>(origin) {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                interrupted.set(mayInterruptIfRunning);
                return false;
            }
        };
        SettableFuture<Integer> request = SettableFuture.create();
        try {
            TaskGroupResult<Void> result = bounded(workers.submit(() -> runtime.group("owned", LONG)
                    .closeGrace(Duration.ZERO)
                    .cancelOn(request)
                    .adopt(FIRST, stubborn)
                    .par(SECOND, inline, () -> {
                        request.set(1);
                        Checkpoints.checkpoint();
                        return 2;
                    })
                    .runAll()));
            cancelled(result.termination(), CANCELLED_BY_CALLER);
            cancelled(result.resultOf(FIRST), CANCELLED_BY_PARENT_SCOPE);
            assertTrue(interrupted.get());
            assertFalse(result.executionExitConfirmed());
            assertEquals(Integer.valueOf(1), result.unexitedExecutions().get(FIRST.name()));
            runtime.close();
            assertFalse(runtime.awaitQuiescence(Duration.ZERO));
            assertTrue(origin.set(1));
            assertTrue(runtime.awaitQuiescence(GUARD));
            assertFalse(result.executionExitConfirmed());
            assertEquals(Integer.valueOf(1), result.unexitedExecutions().get(FIRST.name()));
            cancelled(result.resultOf(FIRST), CANCELLED_BY_PARENT_SCOPE);
            assertFalse(direct.isShutdown());
        } finally {
            origin.set(1);
        }
    }
}
