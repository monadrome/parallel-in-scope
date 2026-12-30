package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_CALLER;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.DEADLINE_EXCEEDED;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.LeanCancellationException;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0201")
class C0201InlineChildTimeoutOriginContractTest extends DeadlineScopeFixture {
    @Test
    void anEarlierInlineChildTimeoutRetainsItsOriginWhenTheParentIsCancelled() throws Exception {
        SettableFuture<Integer> request = SettableFuture.create();
        AtomicInteger aborts = new AtomicInteger();
        AtomicReference<TaskBatchResult<Integer>> nested = new AtomicReference<>();
        TaskGroupResult<Void> parent = bounded(workers.submit(() -> runtime.group("outer", LONG)
                .cancelOn(request)
                .par(FIRST, inline, () -> {
                    nested.set(inline.batch("inner", SHORT)
                            .map(singletonList(1), x -> {
                                try (Checkpoints.Registration hook =
                                        Checkpoints.onCancellation(aborts::incrementAndGet)) {
                                    try {
                                        Checkpoints.checkSleep(LONG);
                                    } catch (LeanCancellationException expired) {
                                        request.set(1);
                                        throw expired;
                                    }
                                    return x;
                                }
                            })
                            .runAll());
                    Checkpoints.checkpoint();
                    return 1;
                })
                .runAll()));
        cancelled(parent.termination(), CANCELLED_BY_CALLER);
        cancelled(parent.resultOf(FIRST), CANCELLED_BY_PARENT_SCOPE);
        assertNotNull(nested.get());
        cancelled(nested.get().termination(), DEADLINE_EXCEEDED);
        cancelled(nested.get().results().get(0), DEADLINE_EXCEEDED);
        assertTrue(aborts.get() <= 1);
    }
}
