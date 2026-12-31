// CONTRACT-TDD-001 | Primary source C-01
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
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0247")
class C0247SharedCutoffContractTest {
    @Test
    void longerExplicitChildOnAnotherRuntimeKeepsParentCutoff() {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ParId id = ParId.of("inline");
        TaskKey<TaskGroupResult<Void>> parent = TaskKey.named("parent");
        TaskKey<Duration> leaf = TaskKey.named("leaf");
        AtomicReference<Duration> before = new AtomicReference<>();
        AtomicReference<Duration> after = new AtomicReference<>();

        try (ParRuntime first = ParRuntime.builder().register(id, direct).build();
                ParRuntime second = ParRuntime.builder().register(id, direct).build()) {
            TaskGroupResult<Void> outer = first.group("outer", Duration.ofSeconds(30))
                    .par(parent, first.par(id), () -> {
                        before.set(Checkpoints.remaining().get());
                        TaskGroupResult<Void> inner = second.group("inner", Duration.ofMinutes(2))
                                .par(leaf, second.par(id), () -> {
                                    Thread.currentThread().interrupt();
                                    try {
                                        Duration budget =
                                                Checkpoints.remaining().get();
                                        assertTrue(Thread.currentThread().isInterrupted());
                                        return budget;
                                    } finally {
                                        Thread.interrupted();
                                    }
                                })
                                .runAll();
                        after.set(Checkpoints.remaining().get());
                        return inner;
                    })
                    .runAll();

            TaskGroupResult<Void> inner = outer.valuesOrThrow().valueOf(parent);
            Duration observed = inner.valuesOrThrow().valueOf(leaf);
            assertEquals(outer.deadlineNanos(), inner.deadlineNanos());
            assertFalse(observed.isNegative());
            assertTrue(before.get().compareTo(Duration.ofSeconds(30)) <= 0);
            assertTrue(observed.compareTo(before.get()) <= 0);
            assertTrue(observed.compareTo(after.get()) >= 0);
            assertFalse(Checkpoints.remaining().isPresent());
        } finally {
            direct.shutdownNow();
        }
    }
}
