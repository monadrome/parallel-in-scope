package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0136")
class C0136LiveBudgetCombineTimeoutContractTest {
    @Test
    void checkedBusinessTimeoutPreservesOrderedNullableSuccesses() throws Exception {
        ParId mapping = ParId.of("mapping");
        ParId combining = ParId.of("combining");
        TimeoutException failure = new TimeoutException("business timeout");
        List<String> expected = Arrays.asList("v3", null, "v1");
        AtomicReference<List<String>> received = new AtomicReference<>();
        AtomicInteger submissions = new AtomicInteger();
        AtomicInteger calls = new AtomicInteger();
        ExecutorService workers = MoreExecutors.newDirectExecutorService();
        ExecutorService terminal = new ForwardingExecutorService() {
            private final ExecutorService direct = MoreExecutors.newDirectExecutorService();

            @Override
            protected ExecutorService delegate() {
                return direct;
            }

            @Override
            public void execute(Runnable command) {
                submissions.incrementAndGet();
                direct.execute(command);
            }
        };
        try (ParRuntime runtime = ParRuntime.builder()
                .register(mapping, workers)
                .register(combining, terminal)
                .build()) {
            BatchOptions options = BatchOptions.timeout("business", Duration.ofSeconds(15))
                    .parallelism(2)
                    .closeGrace(Duration.ofSeconds(3));
            BatchCombinedResult<String, Integer> result = runtime.par(mapping)
                    .<Integer, String, Integer>mapAndCombine(
                            List.of(3, 2, 1),
                            input -> input == 2 ? null : "v" + input,
                            options,
                            runtime.par(combining),
                            values -> {
                                calls.incrementAndGet();
                                received.set(new ArrayList<>(values));
                                throw failure;
                            });
            assertEquals(1, submissions.get());
            assertEquals(1, calls.get());
            assertEquals(expected, received.get());
            assertEquals(expected, result.batchResult().valuesOrThrow());
            assertEquals(
                    TaskTermination.Kind.SUCCESS,
                    result.batchResult().results().get(1).termination().kind());
            assertEquals(
                    TaskTermination.Kind.FAILED,
                    result.terminalResult().termination().kind());
            assertEquals(
                    FailureCause.Kind.USER_CODE_FAILURE,
                    result.terminalResult().failureCause().kind());
            assertSame(failure, result.terminalResult().throwable());
            assertSame(failure, result.terminalResult().failureCause().cause());
            assertEquals(ScopeTermination.Kind.FAILED, result.termination().kind());
            assertEquals(
                    FailureCause.Kind.USER_CODE_FAILURE,
                    result.termination().failureCause().kind());
            assertSame(failure, result.termination().failure());
            assertSame(
                    failure,
                    assertThrows(CompletionException.class, result::orThrow).getCause());
            assertSame(
                    failure,
                    assertThrows(CompletionException.class, result::terminalValueOrThrow)
                            .getCause());
            if (result.terminal() != null) {
                assertEquals(
                        TaskTermination.Kind.FAILED,
                        result.terminal().termination().kind());
                assertEquals(
                        FailureCause.Kind.USER_CODE_FAILURE,
                        result.terminal().termination().failureCause().kind());
                assertSame(failure, result.terminal().failure());
            }
        } finally {
            workers.shutdownNow();
            terminal.shutdownNow();
            workers.awaitTermination(5, TimeUnit.SECONDS);
            terminal.awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
