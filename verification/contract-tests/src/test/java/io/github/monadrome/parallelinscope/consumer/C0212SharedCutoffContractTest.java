package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0212")
class C0212SharedCutoffContractTest {
    @Test
    void preservesAbsoluteCutoffAcrossRuntimeAndCombine() {
        ExecutorService first = MoreExecutors.newDirectExecutorService();
        ExecutorService second = MoreExecutors.newDirectExecutorService();
        ParId id = ParId.of("direct");
        try (ParRuntime owner = ParRuntime.builder().register(id, first).build();
                ParRuntime foreign = ParRuntime.builder().register(id, second).build()) {
            Duration later = Duration.ofHours(2);
            TaskKey<List<Long>> member = TaskKey.named("member");
            TaskKey<Long> terminal = TaskKey.named("terminal");
            TaskGroupResult<Long> outer = owner.group("outer", Duration.ofSeconds(30))
                    .par(member, owner.par(id), TaskOptions.timeout(later), () -> {
                        BatchCombinedResult<Long, List<Long>> nested = foreign.par(id)
                                .batch("nested", later)
                                .map(
                                        Collections.singletonList(1),
                                        x -> foreign.group("empty", later)
                                                .runAll()
                                                .deadlineNanos())
                                .combine(
                                        foreign.par(id),
                                        values -> Arrays.asList(
                                                values.get(0),
                                                foreign.groupInheriting("combined")
                                                        .runAll()
                                                        .deadlineNanos()))
                                .runAll();
                        return nested.terminalValueOrThrow();
                    })
                    .combine(
                            terminal,
                            owner.par(id),
                            TaskOptions.timeout(later),
                            values -> owner.groupInheriting("last").runAll().deadlineNanos())
                    .runAll();

            List<Long> cutoffs = outer.valuesOrThrow().valueOf(member);
            assertEquals(Arrays.asList(outer.deadlineNanos(), outer.deadlineNanos()), cutoffs);
            assertEquals(Long.valueOf(outer.deadlineNanos()), outer.terminalValueOrThrow());
            assertFalse(Checkpoints.remaining().isPresent());
        } finally {
            first.shutdownNow();
            second.shutdownNow();
        }
    }
}
