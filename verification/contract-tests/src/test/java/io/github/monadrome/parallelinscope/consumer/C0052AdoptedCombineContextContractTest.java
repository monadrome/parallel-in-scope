package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.alibaba.ttl.TransmittableThreadLocal;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Adopted work sees its producer binding. A failing inline combine uses the group binding and restores its host. */
@Tag("C-0052")
class C0052AdoptedCombineContextContractTest extends WindowFixture {

    @Test
    void adoptedWorkKeepsExternalContextAndCombineFailureIsObserved() throws Exception {
        ParRuntime runtime = runtime(direct);
        Par inline = runtime.defaultPar();
        TransmittableThreadLocal<String> binding = new TransmittableThreadLocal<>();
        CountDownLatch admitted = new CountDownLatch(1);
        get(worker.submit(() -> binding.set("external")));
        var source = com.google.common.util.concurrent.ListenableFutureTask.create(() -> {
            await(admitted, "group member admitted");
            return binding.get();
        });
        worker.execute(source);
        RuntimeException fault = new IllegalStateException("combine");
        binding.set("admission");
        try {
            TaskGroupResult<Integer> group = runtime.group("adopted", BUDGET)
                    .adopt(TaskKey.<String>named("external"), source)
                    .par(TaskKey.<String>named("ordinary"), inline, () -> {
                        admitted.countDown();
                        return binding.get();
                    })
                    .combine(TaskKey.<Integer>named("last"), inline, values -> {
                        assertEquals("admission", binding.get());
                        binding.set("throwing combine");
                        throw fault;
                    })
                    .runAll();
            assertTrue(group.executionExitConfirmed());
            assertEquals("external", group.resultOf("external").valueOrThrow());
            assertEquals("admission", group.resultOf("ordinary").valueOrThrow());
            assertEquals("admission", binding.get());
            assertEquals("external", get(worker.submit(binding::get)));
            assertEquals(ScopeTermination.Kind.FAILED, group.termination().kind());
            assertSame(fault, group.termination().failureCause().cause());
            assertEquals("last", group.failedTaskName());
            assertSame(
                    fault, group.failedTaskResult().orElseThrow().failureCause().cause());
            sameObservation(group.terminalResult(), group.terminal());
        } finally {
            admitted.countDown();
            binding.remove();
        }
    }
}
