package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.LeanCancellationException;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0213")
class C0213ChildDecisionContractTest {
    @Test
    void keepsTheFirstLocalDecision() {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ParId id = ParId.of("direct");
        SettableFuture<Void> parentRequest = SettableFuture.create();
        SettableFuture<Void> childRequest = SettableFuture.create();
        AtomicReference<TaskBatchResult<Integer>> nested = new AtomicReference<>();
        AtomicReference<Throwable> problem = new AtomicReference<>();
        AtomicBoolean acknowledged = new AtomicBoolean();
        try (ParRuntime runtime = ParRuntime.builder().register(id, direct).build()) {
            Par par = runtime.par(id);
            TaskBatchResult<Integer> outer = par.batch("parent", Duration.ofSeconds(10))
                    .cancelOn(parentRequest)
                    .map(Collections.singletonList(1), x -> {
                        try {
                            nested.set(par.batchInheriting("child")
                                    .cancelOn(childRequest)
                                    .map(Collections.singletonList(x), y -> {
                                        childRequest.set(null);
                                        try {
                                            Checkpoints.checkpoint();
                                        } catch (LeanCancellationException expected) {
                                            acknowledged.set(true);
                                        }
                                        parentRequest.set(null);
                                        return y;
                                    })
                                    .runAll());
                        } catch (Throwable t) {
                            problem.set(t);
                        }
                        return x;
                    })
                    .runAll();
            if (problem.get() != null) throw new AssertionError(problem.get());
            assertTrue(acknowledged.get());
            assertNotNull(nested.get());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    nested.get().termination().cancellationReason().kind());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    outer.termination().cancellationReason().kind());
        } finally {
            direct.shutdownNow();
            Thread.interrupted();
        }
    }
}
