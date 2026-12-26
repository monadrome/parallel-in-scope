package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.alibaba.ttl.TransmittableThreadLocal;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** An exceptional nested exit restores the enclosing budget and bindings. Outer failure restores the worker. */
@Tag("C-0051")
class C0051NestedFailureRestorationContractTest extends WindowFixture {

    @Test
    void borrowedWorkerRestoresBindingsAndNestedBudget() throws Exception {
        ParRuntime runtime = runtime(worker);
        Par par = runtime.defaultPar();
        Par inline = runtime.par(ParId.of("inline"));
        TransmittableThreadLocal<String> binding = new TransmittableThreadLocal<>();
        ThreadLocal<String> ordinary = new ThreadLocal<>();
        get(worker.submit(() -> {
            binding.set("worker only");
            ordinary.set("worker ordinary");
        }));
        ordinary.set("caller ordinary");
        RuntimeException innerFailure = new IllegalStateException("nested failure");
        RuntimeException marker = new IllegalStateException("outer failure");
        try {
            TaskBatchResult<Integer> outer = par.batch(options(1))
                    .<Integer, Integer>map(List.of(1), i -> {
                        assertNull(binding.get());
                        assertEquals("worker ordinary", ordinary.get());
                        Duration outerBefore = Checkpoints.remaining().orElseThrow();
                        binding.set("outer");
                        TaskBatchResult<Integer> capped = inline.batch(
                                        BatchOptions.timeout("capped", Duration.ofHours(4)))
                                .map(List.of(1), j -> {
                                    assertEquals("outer", binding.get());
                                    assertTrue(Checkpoints.remaining()
                                                    .orElseThrow()
                                                    .compareTo(outerBefore)
                                            <= 0);
                                    binding.set("capped");
                                    return j;
                                })
                                .runAll();
                        assertEquals(List.of(1), capped.valuesOrThrow());
                        assertEquals("outer", binding.get());
                        AtomicReference<Duration> small = new AtomicReference<>();
                        TaskBatchResult<Integer> failed = inline.batch(
                                        BatchOptions.timeout("short", Duration.ofSeconds(20)))
                                .<Integer, Integer>map(List.of(1), j -> {
                                    assertEquals("outer", binding.get());
                                    small.set(Checkpoints.remaining().orElseThrow());
                                    binding.set("failed inner");
                                    throw innerFailure;
                                })
                                .runAll();
                        assertSame(
                                innerFailure,
                                failed.results().get(0).failureCause().cause());
                        assertEquals("outer", binding.get());
                        assertTrue(small.get().compareTo(Duration.ofSeconds(20)) <= 0);
                        assertTrue(Checkpoints.remaining().orElseThrow().compareTo(small.get()) > 0);
                        throw marker;
                    })
                    .runAll();
            assertSame(marker, outer.results().get(0).failureCause().cause());
            assertTrue(outer.executionExitConfirmed());
            sameObservation(outer.results().get(0), outer.completions().get(0));
            get(worker.submit(() -> {
                assertEquals("worker only", binding.get());
                assertEquals("worker ordinary", ordinary.get());
                assertTrue(Checkpoints.remaining().isEmpty());
            }));
            assertNull(binding.get());
            assertEquals("caller ordinary", ordinary.get());
        } finally {
            binding.remove();
            ordinary.remove();
        }
    }
}
