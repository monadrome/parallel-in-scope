package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Failures recorded before a request retain input priority even when the second handoff runs first. */
@Tag("C-0046")
class C0046BatchFailureBeforeRequestContractTest extends WindowFixture {

    @Test
    void failurePriorityUsesInputOrderDespiteLaterRequest() throws Exception {
        BlockingQueue<Runnable> handoffs = new LinkedBlockingQueue<>();
        Par par = runtime(executor(handoffs::add)).defaultPar();
        List<RuntimeException> failures = List.of(
                new IllegalStateException("first"),
                new IllegalStateException("second"),
                new IllegalStateException("third"));
        List<Integer> entries = new CopyOnWriteArrayList<>();
        SettableFuture<Void> signal = SettableFuture.create();
        Future<TaskBatchResult<Integer>> call =
                caller.submit(() -> par.batch(options(3).cancelOn(signal))
                        .<Integer, Integer>map(List.of(0, 1, 2), i -> {
                            entries.add(i);
                            throw failures.get(i);
                        })
                        .runAll());
        Runnable firstHandoff = next(handoffs);
        next(handoffs).run();
        Runnable pending = next(handoffs);
        firstHandoff.run();
        List<Integer> failed = List.copyOf(entries);
        assertEquals(2, failed.size());
        assertNotEquals(failed.get(0), failed.get(1));
        assertTrue(signal.set(null));
        pending.run();
        TaskBatchResult<Integer> result = get(call);
        assertEquals(failed, entries);
        RuntimeException selected = failures.get(Math.min(failed.get(0), failed.get(1)));
        assertEquals(ScopeTermination.Kind.FAILED, result.termination().kind());
        assertSame(selected, result.termination().failureCause().cause());
        assertSame(
                selected, result.failedTaskResult().orElseThrow().failureCause().cause());
        for (int i = 0; i < 3; i++) {
            if (failed.contains(i)) {
                assertSame(
                        failures.get(i), result.results().get(i).failureCause().cause());
            } else {
                cancelled(result.results().get(i), CANCELLED_BY_PARENT_SCOPE);
            }
            sameObservation(result.results().get(i), result.completions().get(i));
        }
    }
}
