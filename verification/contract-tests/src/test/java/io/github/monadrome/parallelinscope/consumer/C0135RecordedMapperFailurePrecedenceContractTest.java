package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskExitObservation;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0135")
class C0135RecordedMapperFailurePrecedenceContractTest {
    @Test
    void settledMapperFailureOutranksLaterCallerCancellation() throws Exception {
        ParId id = ParId.of("batch");
        SettableFuture<Void> signal = SettableFuture.create();
        IllegalStateException failure = new IllegalStateException("mapper failure");
        AtomicInteger failedIndex = new AtomicInteger(-1);
        AtomicBoolean completedByMapper = new AtomicBoolean();
        AtomicInteger combines = new AtomicInteger();
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        try (ParRuntime runtime = ParRuntime.builder().register(id, executor).build()) {
            BatchOptions options = BatchOptions.timeout("precedence", Duration.ofSeconds(15))
                    .parallelism(1)
                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                    .cancelOn(signal)
                    .closeGrace(Duration.ofSeconds(3));
            BatchCombinedResult<Integer, Integer> result = runtime.par(id)
                    .mapAndCombine(
                            List.of(0, 1),
                            index -> {
                                if (failedIndex.compareAndSet(-1, index)) {
                                    throw failure;
                                }
                                completedByMapper.set(
                                        signal.setException(new IllegalArgumentException("caller signal")));
                                Checkpoints.checkpoint();
                                return index;
                            },
                            options,
                            runtime.par(id),
                            values -> {
                                combines.incrementAndGet();
                                return values.size();
                            });
            assertTrue(completedByMapper.get());
            assertTrue(signal.isDone());
            assertEquals(0, combines.get());
            assertEquals(2, result.batchResult().results().size());
            int first = failedIndex.get();
            assertTrue(first == 0 || first == 1);
            ImmediateResult<Integer> failed = result.batchResult().results().get(first);
            ImmediateResult<Integer> cancelled = result.batchResult().results().get(1 - first);
            assertEquals(TaskTermination.Kind.FAILED, failed.termination().kind());
            assertEquals(
                    FailureCause.Kind.USER_CODE_FAILURE, failed.failureCause().kind());
            assertSame(failure, failed.throwable());
            assertSame(failure, failed.failureCause().cause());
            assertEquals(TaskTermination.Kind.CANCELLED, cancelled.termination().kind());
            assertEquals(
                    TaskTermination.Kind.CANCELLED,
                    result.terminalResult().termination().kind());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                    cancelled.cancellationReason().kind());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                    result.terminalResult().cancellationReason().kind());
            assertEquals(ScopeTermination.Kind.FAILED, result.termination().kind());
            assertSame(failure, result.termination().failure());
            assertEquals(
                    FailureCause.Kind.USER_CODE_FAILURE,
                    result.termination().failureCause().kind());
            assertSame(failure, assertThrows(IllegalStateException.class, result::orThrow));
            assertSame(failure, assertThrows(IllegalStateException.class, result::terminalValueOrThrow));
            TaskExitObservation<Integer> failedExit =
                    result.batchResult().completions().get(first);
            if (failedExit != null) {
                assertEquals(
                        TaskTermination.Kind.FAILED, failedExit.termination().kind());
                assertEquals(
                        FailureCause.Kind.USER_CODE_FAILURE,
                        failedExit.termination().failureCause().kind());
                assertSame(failure, failedExit.failure());
            }
            TaskExitObservation<Integer> cancelledExit =
                    result.batchResult().completions().get(1 - first);
            if (cancelledExit != null) {
                assertEquals(
                        TaskTermination.Kind.CANCELLED,
                        cancelledExit.termination().kind());
                assertEquals(
                        cancelled.cancellationReason().kind(),
                        cancelledExit.termination().cancellationReason().kind());
            }
            if (result.terminal() != null) {
                assertEquals(
                        TaskTermination.Kind.CANCELLED,
                        result.terminal().termination().kind());
                assertEquals(
                        result.terminalResult().cancellationReason().kind(),
                        result.terminal().termination().cancellationReason().kind());
            }
        } finally {
            signal.cancel(false);
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
