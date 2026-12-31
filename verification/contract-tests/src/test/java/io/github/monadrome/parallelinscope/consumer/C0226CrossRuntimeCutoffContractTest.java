// CONTRACT-TDD-001 | C-01 | An explicit nested budget cannot extend an ancestor's cutoff.
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0226")
class C0226CrossRuntimeCutoffContractTest {
    @Test
    void explicitChildUsesTheOriginalAbsoluteDeadline() {
        ExecutorService outerExecutor = MoreExecutors.newDirectExecutorService();
        ExecutorService innerExecutor = MoreExecutors.newDirectExecutorService();
        ParId outerId = ParId.of("outer");
        ParId innerId = ParId.of("inner");
        TaskKey<TaskGroupResult<Void>> parent = TaskKey.named("parent");
        TaskKey<Duration> leaf = TaskKey.named("leaf");
        AtomicReference<Duration> before = new AtomicReference<>();
        AtomicBoolean preserved = new AtomicBoolean();

        try (ParRuntime outer =
                        ParRuntime.builder().register(outerId, outerExecutor).build();
                ParRuntime inner =
                        ParRuntime.builder().register(innerId, innerExecutor).build()) {
            assertFalse(Checkpoints.remaining().isPresent());
            TaskGroupResult<Void> result = outer.group("root", Duration.ofSeconds(30))
                    .par(parent, outer.par(outerId), () -> {
                        before.set(Checkpoints.remaining().get());
                        return inner.group("nested", Duration.ofSeconds(90))
                                .par(
                                        leaf,
                                        inner.par(innerId),
                                        TaskOptions.timeout(Duration.ofSeconds(Long.MAX_VALUE)),
                                        () -> {
                                            Thread.currentThread().interrupt();
                                            try {
                                                Duration remaining =
                                                        Checkpoints.remaining().get();
                                                preserved.set(
                                                        Thread.currentThread().isInterrupted());
                                                return remaining;
                                            } finally {
                                                Thread.interrupted();
                                            }
                                        })
                                .runAll();
                    })
                    .runAll();

            TaskGroupResult<Void> child = result.valuesOrThrow().valueOf(parent);
            Duration remaining = child.valuesOrThrow().valueOf(leaf);
            assertEquals(result.deadlineNanos(), child.deadlineNanos());
            assertFalse(remaining.isNegative());
            assertTrue(remaining.compareTo(before.get()) <= 0);
            assertTrue(preserved.get());
            assertFalse(Checkpoints.remaining().isPresent());
        } finally {
            innerExecutor.shutdownNow();
            outerExecutor.shutdownNow();
        }
    }
}
