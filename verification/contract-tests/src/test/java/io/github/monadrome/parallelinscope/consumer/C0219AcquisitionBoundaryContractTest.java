package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.LeanCancellationException;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0219")
class C0219AcquisitionBoundaryContractTest {
    @Test
    void distinguishesAcquiredPermitFromUnsuccessfulWait() {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ParId id = ParId.of("direct");
        try (ParRuntime runtime = ParRuntime.builder().register(id, direct).build()) {
            for (boolean available : new boolean[] {true, false}) {
                SettableFuture<Void> request = SettableFuture.create();
                AtomicBoolean boundary = new AtomicBoolean();
                AtomicBoolean returnedPermit = new AtomicBoolean();
                AtomicBoolean cancelledWait = new AtomicBoolean();
                AtomicBoolean confirmed = new AtomicBoolean();
                AtomicReference<Throwable> problem = new AtomicReference<>();
                Semaphore probe = new Semaphore(available ? 1 : 0) {
                    private boolean attempt(int permits) {
                        boolean acquired = super.tryAcquire(permits);
                        boundary.set(true);
                        request.set(null);
                        return acquired;
                    }

                    @Override
                    public boolean tryAcquire(long limit, TimeUnit unit) {
                        return attempt(1);
                    }

                    @Override
                    public boolean tryAcquire(int permits, long limit, TimeUnit unit) {
                        return attempt(permits);
                    }
                };
                TaskBatchResult<Integer> result = runtime.par(id)
                        .batch("acquire", Duration.ofSeconds(10))
                        .cancelOn(request)
                        .map(Collections.singletonList(1), x -> {
                            try {
                                try {
                                    returnedPermit.set(Checkpoints.checkTryAcquire(probe, Duration.ofMillis(100)));
                                } catch (LeanCancellationException expected) {
                                    cancelledWait.set(true);
                                }
                                try {
                                    Checkpoints.checkpoint();
                                } catch (LeanCancellationException expected) {
                                    confirmed.set(true);
                                }
                            } catch (Throwable t) {
                                problem.set(t);
                            }
                            return x;
                        })
                        .runAll();
                if (problem.get() != null) throw new AssertionError(problem.get());
                assertTrue(boundary.get());
                assertTrue(confirmed.get());
                assertEquals(available, returnedPermit.get());
                assertEquals(!available, cancelledWait.get());
                assertEquals(0, probe.availablePermits());
                assertEquals(
                        CancellationReason.Kind.CANCELLED_BY_CALLER,
                        result.termination().cancellationReason().kind());
            }
        } finally {
            direct.shutdownNow();
            Thread.interrupted();
        }
    }
}
