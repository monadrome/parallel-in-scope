package io.github.monadrome.parallelinscope.consumer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * A refill cancelled between handoff and invocation cannot start its body or admit another element.
 */
@Tag("C-0039")
class C0039CancelledRefillContractTest extends ExecutionContextFixture {

    @Test
    void cancellationPreventsQueuedRefillAndFurtherHandoffs() throws Exception {
        SettableFuture<Void> cancel = SettableFuture.create();
        BlockingQueue<Runnable> pending = new LinkedBlockingQueue<>();
        List<Integer> entered = new CopyOnWriteArrayList<>();
        try (ParRuntime rt = runtime(intercept(pending::add), direct)) {
            Future<TaskBatchResult<Integer>> scope = caller.submit(() -> rt.defaultPar()
                    .map(
                            List.of(0, 1, 2),
                            i -> {
                                entered.add(i);
                                return i;
                            },
                            options(1).cancelOn(cancel)));
            Runnable first = pending.poll(WAIT, SECONDS);
            assertThat(first).isNotNull();
            first.run();
            Runnable claimed = pending.poll(WAIT, SECONDS);
            assertThat(claimed).isNotNull();
            cancel.set(null);
            var result = scope.get(WAIT, SECONDS);
            claimed.run();
            assertThat(pending).isEmpty();
            assertThat(entered).containsExactly(0);
            assertThat(result.results().get(0).successful()).isTrue();
            for (int i : List.of(1, 2)) {
                cancelled(result.results().get(i), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
                neverStarted(result.completions().get(i));
            }
        }
    }
}
