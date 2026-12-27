package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0168")
class C0168MixedBatchFailureSelectionContractTest {
    @Test
    public void inputOrderSelectsFailureAndUserCancellationRemainsFailure() {
        ExecutorService pool = Executors.newFixedThreadPool(3);
        ParRuntime runtime =
                ParRuntime.builder().register(ParId.of("main"), pool).build();
        CountDownLatch releasePrimary = new CountDownLatch(1);
        try {
            Par par = runtime.par(ParId.of("main"));
            IllegalStateException primary = new IllegalStateException("primary");
            ArithmeticException secondary = new ArithmeticException("secondary");
            TaskBatchResult<String> batch = par.batch("attribution", Duration.ofSeconds(30))
                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                    .parallelism(2)
                    .map(Arrays.asList("primary", "secondary", "sibling"), input -> {
                        if ("primary".equals(input)) {
                            if (!Uninterruptibles.awaitUninterruptibly(
                                    releasePrimary, 10, java.util.concurrent.TimeUnit.SECONDS))
                                throw new AssertionError("missing second mapper");
                            throw primary;
                        }
                        if ("secondary".equals(input)) {
                            throw secondary;
                        }
                        // While the primary holds one slot, this refill witnesses the other slot settling.
                        releasePrimary.countDown();
                        return "sibling-ok";
                    })
                    .runAll();
            assertEquals(ScopeTermination.Kind.FAILED, batch.termination().kind());
            assertSame(primary, batch.termination().failure());
            assertNull(batch.termination().failedTask());
            assertSame(primary, batch.results().get(0).throwable());
            assertSame(secondary, batch.results().get(1).throwable());
            assertEquals("sibling-ok", batch.results().get(2).termination().value());
            assertSame(primary, batch.failedTaskResult().get().throwable());
            assertSame(primary, assertThrows(IllegalStateException.class, batch::orThrow));
            assertSame(primary, assertThrows(IllegalStateException.class, batch::valuesOrThrow));
            CancellationException stop = new CancellationException("user-stop");
            TaskBatchResult<String> userStop = par.batch("user-stop", Duration.ofSeconds(30))
                    .<String, String>map(Collections.singletonList("x"), ignored -> {
                        throw stop;
                    })
                    .runAll();
            ImmediateResult<String> stopped = userStop.results().get(0);
            assertEquals(TaskTermination.Kind.FAILED, stopped.termination().kind());
            assertEquals(
                    FailureCause.Kind.USER_CODE_FAILURE, stopped.failureCause().kind());
            assertSame(stop, stopped.throwable());
            assertSame(stop, userStop.termination().failure());
            assertNotNull(userStop.completions().get(0));
            assertSame(stop, userStop.completions().get(0).failure());
            assertSame(
                    stop,
                    assertThrows(
                                    ExecutionException.class,
                                    () -> stopped.asFuture().get())
                            .getCause());
        } finally {
            releasePrimary.countDown();
            runtime.close();
            pool.shutdownNow();
        }
    }
}
