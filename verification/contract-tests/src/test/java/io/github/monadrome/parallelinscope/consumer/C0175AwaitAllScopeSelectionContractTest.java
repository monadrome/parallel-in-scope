package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ThreadFactoryBuilder;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Tag("C-0175")
class C0175AwaitAllScopeSelectionContractTest {
    private static final class SignalExecutor extends ThreadPoolExecutor {
        private final AtomicBoolean secondMapperRan;
        private final CountDownLatch secondCommandReturned;

        SignalExecutor(AtomicBoolean secondMapperRan, CountDownLatch secondCommandReturned) {
            super(
                    2,
                    2,
                    0L,
                    TimeUnit.MILLISECONDS,
                    new LinkedBlockingQueue<>(),
                    new ThreadFactoryBuilder().setDaemon(true).build());
            this.secondMapperRan = secondMapperRan;
            this.secondCommandReturned = secondCommandReturned;
        }

        @Override
        protected void afterExecute(Runnable command, Throwable failure) {
            super.afterExecute(command, failure);
            if (secondMapperRan.get()) {
                secondCommandReturned.countDown();
            }
        }
    }

    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void selectsFirstInputFailureAfterSecondCommandHasReturned() throws Exception {
        RuntimeException first = new IllegalStateException("first");
        RuntimeException second = new IllegalArgumentException("second");
        AtomicBoolean secondMapperRan = new AtomicBoolean();
        AtomicBoolean secondReturnObserved = new AtomicBoolean();
        CountDownLatch secondCommandReturned = new CountDownLatch(1);
        SignalExecutor executor = new SignalExecutor(secondMapperRan, secondCommandReturned);
        ParId id = ParId.of("workers");

        try (ParRuntime runtime = ParRuntime.builder().register(id, executor).build()) {
            TaskBatchResult<Integer> result = runtime.par(id)
                    .batch("failure-selection", Duration.ofSeconds(30))
                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                    .parallelism(2)
                    .<Integer, Integer>map(Arrays.asList(0, 1), input -> {
                        if (input == 0) {
                            secondReturnObserved.set(
                                    assertDoesNotThrow(() -> secondCommandReturned.await(10, TimeUnit.SECONDS)));
                            throw first;
                        }
                        secondMapperRan.set(true);
                        throw second;
                    })
                    .runAll();

            assertTrue(secondReturnObserved.get());
            assertEquals(2, result.results().size());
            assertEquals(
                    TaskTermination.Kind.FAILED,
                    result.results().get(0).termination().kind());
            assertEquals(
                    TaskTermination.Kind.FAILED,
                    result.results().get(1).termination().kind());
            assertSame(first, result.results().get(0).throwable());
            assertSame(second, result.results().get(1).throwable());
            assertSame(result.results().get(0), result.failedTaskResult().orElseThrow());
            assertEquals(ScopeTermination.Kind.FAILED, result.termination().kind());
            assertSame(first, result.termination().failure());
            assertThatThrownBy(result::orThrow).isSameAs(first);
            assertThatThrownBy(result::valuesOrThrow).isSameAs(first);
        } finally {
            secondCommandReturned.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }
}
