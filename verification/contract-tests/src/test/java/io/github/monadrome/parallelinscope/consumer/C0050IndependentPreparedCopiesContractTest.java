package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.alibaba.ttl.TransmittableThreadLocal;
import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Refills, members, and terminal combines use independent copies of the preparation-time binding. */
@Tag("C-0050")
class C0050IndependentPreparedCopiesContractTest extends WindowFixture {

    @Test
    void deferredTasksUseIndependentCopiesFromPreparation() throws Exception {
        TransmittableThreadLocal<List<String>> carrier = new TransmittableThreadLocal<List<String>>() {
            @Override
            public List<String> copy(List<String> value) {
                return new ArrayList<>(value);
            }
        };
        AtomicBoolean first = new AtomicBoolean();
        ParRuntime runtime = runtime(executor(command -> {
            if (first.compareAndSet(true, false)) {
                carrier.get().add("after preparation");
            }
            worker.execute(command);
        }));
        Par par = runtime.defaultPar();
        try {
            for (boolean group : List.of(false, true)) {
                carrier.set(new ArrayList<>(List.of("prepared")));
                first.set(!group);
                if (group) {
                    TaskGroupResult<String> result = runtime.group("context", BUDGET)
                            .par(TaskKey.<String>named("one"), par, () -> readAndChange(carrier, "one"))
                            .par(TaskKey.<String>named("two"), par, () -> readAndChange(carrier, "two"))
                            .combine(TaskKey.<String>named("last"), par, v -> readAndChange(carrier, "last"))
                            .runAll();
                    assertEquals("prepared", result.terminalValueOrThrow());
                    for (String member : List.of("one", "two")) {
                        assertEquals("prepared", result.resultOf(member).valueOrThrow());
                        sameObservation(
                                result.resultOf(member), result.members().get(member));
                    }
                    sameObservation(result.terminalResult(), result.terminal());
                } else {
                    BatchCombinedResult<String, String> result = par.mapAndCombine(
                            List.of(1, 2),
                            i -> readAndChange(carrier, "element" + i),
                            options(1),
                            par,
                            v -> readAndChange(carrier, "terminal"));
                    assertEquals(
                            List.of("prepared", "prepared"),
                            result.batchResult().valuesOrThrow());
                    assertEquals("prepared", result.terminalValueOrThrow());
                    sameObservation(result.terminalResult(), result.terminal());
                }
                assertEquals(group ? List.of("prepared") : List.of("prepared", "after preparation"), carrier.get());
            }
        } finally {
            carrier.remove();
        }
    }

    private static String readAndChange(TransmittableThreadLocal<List<String>> carrier, String marker) {
        String before = String.join(",", carrier.get());
        carrier.get().add(marker);
        return before;
    }
}
