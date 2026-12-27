package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.GroupValues;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0167")
class C0167ConcurrentGroupValueViewsContractTest {
    @Test
    public void groupLookupUsesDeclarationOrderAndOriginalKeys() throws Exception {
        ExecutorService poolA = Executors.newSingleThreadExecutor();
        ExecutorService poolB = Executors.newSingleThreadExecutor();
        ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("a"), poolA)
                .register(ParId.of("b"), poolB)
                .build();
        CountDownLatch releaseFirst = new CountDownLatch(1);
        try {
            TaskKey<String> first = TaskKey.named("first");
            TaskKey<String> second = TaskKey.named("second");
            TaskKey<String> total = TaskKey.named("total");
            AtomicReference<GroupValues> observed = new AtomicReference<GroupValues>();
            TaskGroupResult<String> run = runtime.group("ordered", Duration.ofSeconds(30))
                    .par(first, runtime.par(ParId.of("a")), () -> {
                        if (!releaseFirst.await(10, java.util.concurrent.TimeUnit.SECONDS))
                            throw new AssertionError("missing second member");
                        return "alpha";
                    })
                    .par(second, runtime.par(ParId.of("b")), () -> {
                        // The queued release runs after this single worker returns from the second command.
                        poolB.execute(releaseFirst::countDown);
                        return null;
                    })
                    .combine(total, runtime.par(ParId.of("a")), values -> {
                        observed.set(values);
                        return null;
                    })
                    .runAll();
            GroupValues values = run.valuesOrThrow();
            GroupValues duringCombine = observed.get();
            assertNotNull(duringCombine);
            assertTrue(run.termination().successful());
            assertEquals(2, values.size());
            assertEquals("alpha", values.valueAt(0));
            assertNull(values.valueAt(1));
            assertEquals("alpha", values.valueOf(first));
            assertNull(duringCombine.valueAt(1));
            assertEquals("alpha", duringCombine.valueOf(first));
            assertEquals(
                    Arrays.asList("first", "second"),
                    new ArrayList<String>(run.results().keySet()));
            assertFalse(run.results().containsKey("total"));
            assertFalse(run.members().containsKey("total"));
            assertNotNull(run.terminalResult());
            assertTrue(run.terminalResult().successful());
            assertNull(run.terminalValueOrThrow());
            assertNull(run.resultOf(total).valueOrThrow());
            assertEquals("alpha", run.resultAt(0).valueOrThrow());
            assertNull(run.resultAt(1).valueOrThrow());
            TaskKey<String> fresh = TaskKey.named("first");
            assertThrows(IllegalArgumentException.class, () -> values.valueOf(fresh));
            assertThrows(IllegalArgumentException.class, () -> run.resultOf(fresh));
            assertThrows(IllegalArgumentException.class, () -> values.valueOf(total));
            assertThrows(IllegalArgumentException.class, () -> run.resultOf("total"));
            assertThrows(IndexOutOfBoundsException.class, () -> run.resultAt(-1));
            assertThrows(IndexOutOfBoundsException.class, () -> run.resultAt(2));
        } finally {
            releaseFirst.countDown();
            runtime.close();
            poolA.shutdownNow();
            poolB.shutdownNow();
        }
    }
}
