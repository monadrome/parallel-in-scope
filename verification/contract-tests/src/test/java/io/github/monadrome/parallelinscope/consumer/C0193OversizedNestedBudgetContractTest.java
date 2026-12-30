package io.github.monadrome.parallelinscope.consumer;

import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.time.Duration;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0193")
class C0193OversizedNestedBudgetContractTest extends DeadlineScopeFixture {
    @Test
    void anOversizeBudgetCannotExtendTheCutoffAcrossRuntimes() throws Exception {
        assertFalse(Checkpoints.remaining().isPresent());
        try (ParRuntime other = ParRuntime.builder().register(DIRECT, direct).build()) {
            TaskKey<Long> observed = TaskKey.named("observed");
            TaskGroupResult<Void> parent = runtime.group("parent", LONG)
                    .par(
                            observed,
                            inline,
                            TaskOptions.timeout(HUGE),
                            () -> other.group("nested", HUGE)
                                    .par(FIRST, other.par(DIRECT), () -> 1)
                                    .runAll()
                                    .orThrow()
                                    .deadlineNanos())
                    .runAll()
                    .orThrow();
            assertEquals(
                    Long.valueOf(parent.deadlineNanos()),
                    parent.resultOf(observed).valueOrThrow());
            TaskBatchResult<Duration> huge = inline.batch("large", HUGE)
                    .map(singletonList(1), x -> Checkpoints.remaining().get())
                    .runAll()
                    .orThrow();
            assertTrue(huge.valuesOrThrow().get(0).compareTo(LONG) > 0);
        }
        assertFalse(Checkpoints.remaining().isPresent());
    }
}
