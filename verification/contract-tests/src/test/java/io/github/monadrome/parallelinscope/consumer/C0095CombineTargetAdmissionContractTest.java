package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.github.monadrome.parallelinscope.ExecutorDependencyReport;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0095")
class C0095CombineTargetAdmissionContractTest extends DependencyReportFixture {
    @Test // CONTRACT-TDD-009
    void nestedCombineTargetIsRecordedBeforeElementsFinish() {
        ParId caller = ParId.of("caller");
        ParId mapper = ParId.of("mapper");
        ParId combiner = ParId.of("combiner");
        ParRuntime runtime = build(ParRuntime.builder()
                .register(caller, directExecutor())
                .register(mapper, directExecutor())
                .register(combiner, directExecutor()));
        AtomicReference<ExecutorDependencyReport> duringMapper = new AtomicReference<>();
        AtomicBoolean combined = new AtomicBoolean();

        runtime.par(caller)
                .map(
                        ONE,
                        value -> {
                            runtime.par(mapper)
                                    .<Integer, Integer, Integer>mapAndCombine(
                                            ONE,
                                            ignored -> {
                                                duringMapper.set(runtime.executorDependencyReport());
                                                throw new IllegalStateException("element failed");
                                            },
                                            INNER,
                                            runtime.par(combiner),
                                            values -> {
                                                combined.set(true);
                                                return values.get(0);
                                            });
                            return value;
                        },
                        OUTER)
                .orThrow();

        assertNotNull(duringMapper.get());
        assertFalse(combined.get());
        assertDependencies(duringMapper.get(), pair(ids(caller), ids(mapper)), pair(ids(caller), ids(combiner)));
    }
}
