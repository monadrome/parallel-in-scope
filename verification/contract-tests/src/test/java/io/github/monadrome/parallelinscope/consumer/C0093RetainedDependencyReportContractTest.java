package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.ExecutorDependencyReport;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.util.Arrays;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0093")
class C0093RetainedDependencyReportContractTest extends DependencyReportFixture {
    @Test // CONTRACT-TDD-007
    void retainedReportKeepsBothViewsAtItsOriginalVersion() {
        ParId first = ParId.of("first");
        ParId second = ParId.of("second");
        ParRuntime runtime =
                build(ParRuntime.builder().register(first, directExecutor()).register(second, directExecutor()));

        admit(runtime.par(first), runtime.par(second));
        ExecutorDependencyReport retained = runtime.executorDependencyReport();
        assertDependencies(retained, pair(ids(first), ids(second)));

        admit(runtime.par(second), runtime.par(first));
        ExecutorDependencyReport current = runtime.executorDependencyReport();

        assertDependencies(current, pair(ids(first), ids(second)), pair(ids(second), ids(first)));
        assertEquals(1, current.cyclicComponents().size());
        assertEquals(
                Arrays.asList(ids(first), ids(second)),
                current.cyclicComponents().get(0).members());
        assertDependencies(retained, pair(ids(first), ids(second)));
        assertTrue(retained.cyclicComponents().isEmpty());
    }
}
