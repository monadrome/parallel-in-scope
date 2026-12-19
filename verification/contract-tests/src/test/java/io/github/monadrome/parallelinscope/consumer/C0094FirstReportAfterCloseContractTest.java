package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.monadrome.parallelinscope.ExecutorDependencyReport;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.util.Collections;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0094")
class C0094FirstReportAfterCloseContractTest extends DependencyReportFixture {
    @Test // CONTRACT-TDD-008
    void reportCanBeObtainedAndReadAfterClose() {
        ParId entry = ParId.of("after-close");
        ParRuntime runtime = build(ParRuntime.builder().register(entry, directExecutor()));
        admit(runtime.par(entry), runtime.par(entry));

        runtime.close();

        ExecutorDependencyReport report = runtime.executorDependencyReport();
        assertDependencies(report, pair(ids(entry), ids(entry)));
        assertEquals(1, report.cyclicComponents().size());
        assertEquals(
                Collections.singletonList(ids(entry)),
                report.cyclicComponents().get(0).cycle());
    }
}
