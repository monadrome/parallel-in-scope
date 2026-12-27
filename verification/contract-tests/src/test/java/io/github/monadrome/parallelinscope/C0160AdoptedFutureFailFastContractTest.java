package io.github.monadrome.parallelinscope;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.util.concurrent.ForwardingListenableFuture;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0160")
class C0160AdoptedFutureFailFastContractTest {
    @Test
    void siblingFailureRequestsInterruptingCancellationOfAdoptedSource() throws Exception {
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            AtomicReference<Boolean> interruptRequested = new AtomicReference<>();
            SettableFuture<String> pending = SettableFuture.create();
            ListenableFuture<String> source =
                    new ForwardingListenableFuture.SimpleForwardingListenableFuture<String>(pending) {
                        @Override
                        public boolean cancel(boolean mayInterruptIfRunning) {
                            interruptRequested.compareAndSet(null, mayInterruptIfRunning);
                            return super.cancel(mayInterruptIfRunning);
                        }
                    };
            TaskKey<String> adopted = TaskKey.named("pending");
            TaskKey<String> failing = TaskKey.named("failing");
            IllegalStateException failure = new IllegalStateException("member failed");
            ExecutorService executor = MoreExecutors.newDirectExecutorService();
            ParId id = ParId.of("direct");
            try (ParRuntime runtime =
                    ParRuntime.builder().register(id, executor).build()) {
                try {
                    TaskGroupResult<Void> group = runtime.group("adoption", Duration.ofSeconds(30))
                            .joinPolicy(JoinPolicy.FAIL_FAST)
                            .closeGrace(Duration.ofSeconds(10))
                            .adopt(adopted, source)
                            .par(failing, runtime.par(id), () -> {
                                throw failure;
                            })
                            .runAll();

                    assertEquals(
                            ScopeTermination.Kind.FAILED, group.termination().kind());
                    assertSame(failure, group.termination().failure());
                    ImmediateResult<String> result = group.resultOf(adopted);
                    assertEquals(
                            TaskTermination.Kind.CANCELLED, result.termination().kind());
                    assertEquals(
                            CancellationReason.Kind.ABORTED_BY_FAIL_FAST,
                            java.util.Objects.requireNonNull(result.cancellationReason())
                                    .kind());
                    assertEquals(Boolean.TRUE, interruptRequested.get());
                    assertTrue(pending.isCancelled());
                    assertTrue(group.executionExitConfirmed());
                } finally {
                    runtime.close();
                    assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(10)));
                }
            } finally {
                executor.shutdownNow();
                assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
            }
        });
    }
}
