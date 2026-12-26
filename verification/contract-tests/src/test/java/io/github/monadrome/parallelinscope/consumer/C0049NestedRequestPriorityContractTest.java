package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_CALLER;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Interruption inside the nested call establishes which cancellation reached that scope first. */
@Tag("C-0049")
class C0049NestedRequestPriorityContractTest extends WindowFixture {

    @Test
    void nestedScopeKeepsFirstCommittedRequestOrAncestor() throws Exception {
        ParRuntime runtime = runtime(worker);
        Par outer = runtime.defaultPar();
        Par inner = runtime.par(ParId.of("inline"));
        for (boolean parentFirst : List.of(true, false)) {
            HeldExecution held = new HeldExecution();
            SettableFuture<Void> parentRequest = SettableFuture.create();
            SettableFuture<Void> childRequest = SettableFuture.create();
            AtomicReference<TaskBatchResult<Integer>> child = new AtomicReference<>();
            Future<TaskBatchResult<Integer>> call =
                    caller.submit(() -> outer.batch(options(1).cancelOn(parentRequest))
                            .map(List.of(1), i -> {
                                child.set(inner.batch(options(1).cancelOn(childRequest))
                                        .map(List.of(i), j -> held.run())
                                        .runAll());
                                return i;
                            })
                            .runAll());
            try {
                await(held.entered, "nested execution entered");
                SettableFuture<Void> first = parentFirst ? parentRequest : childRequest;
                SettableFuture<Void> second = parentFirst ? childRequest : parentRequest;
                assertTrue(first.cancel(false));
                await(held.interrupted, "first cancellation reached nested execution");
                assertTrue(second.set(null));
                held.release.countDown();
                TaskBatchResult<Integer> enclosing = get(call);
                assertTrue(enclosing.executionExitConfirmed());
                cancelled(enclosing.termination(), CANCELLED_BY_CALLER);
                cancelled(enclosing.results().get(0), CANCELLED_BY_PARENT_SCOPE);
                TaskBatchResult<Integer> nested = child.get();
                assertNotNull(nested);
                assertTrue(nested.executionExitConfirmed());
                cancelled(nested.termination(), parentFirst ? CANCELLED_BY_PARENT_SCOPE : CANCELLED_BY_CALLER);
                cancelled(nested.results().get(0), CANCELLED_BY_PARENT_SCOPE);
                sameObservation(nested.results().get(0), nested.completions().get(0));
                assertTrue(held.acknowledged.get());
            } finally {
                held.release.countDown();
            }
        }
    }
}
