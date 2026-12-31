// CONTRACT-TDD-201 | C-01 Effective cutoff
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
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0253")
class C0253GaugeEffectiveCutoffContractTest {
    @Test
    void longerExplicitBudgetsPreserveTheEnclosingCutoff() {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ParId id = ParId.of("inline");
        TaskKey<TaskGroupResult<Void>> parent = TaskKey.named("parent");
        TaskKey<Duration> probe = TaskKey.named("probe");
        Duration[] bounds = new Duration[2];

        try (ParRuntime a = ParRuntime.builder().register(id, direct).build();
                ParRuntime b = ParRuntime.builder().register(id, direct).build()) {
            TaskGroupResult<Void> outer = a.group("outer", Duration.ofSeconds(30))
                    .par(parent, a.par(id), () -> {
                        bounds[0] = Checkpoints.remaining().get();
                        TaskGroupResult<Void> inner = a.group("inner", Duration.ofMinutes(5))
                                .par(
                                        probe,
                                        a.par(id),
                                        () -> b.par(id)
                                                .batch("remote", Duration.ofHours(1))
                                                .map(
                                                        Collections.singletonList(1),
                                                        i -> Checkpoints.remaining()
                                                                .get())
                                                .runAll()
                                                .valuesOrThrow()
                                                .get(0))
                                .runAll();
                        bounds[1] = Checkpoints.remaining().get();
                        return inner;
                    })
                    .runAll();

            TaskGroupResult<Void> inner = outer.valuesOrThrow().valueOf(parent);
            Duration observed = inner.valuesOrThrow().valueOf(probe);
            assertEquals(outer.deadlineNanos(), inner.deadlineNanos());
            assertFalse(observed.isNegative());
            assertTrue(observed.compareTo(bounds[0]) <= 0);
            assertTrue(observed.compareTo(bounds[1]) >= 0);
        } finally {
            direct.shutdownNow();
        }
    }
}
