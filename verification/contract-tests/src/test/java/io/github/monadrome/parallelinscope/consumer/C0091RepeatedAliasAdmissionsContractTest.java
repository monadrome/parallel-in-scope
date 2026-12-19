package io.github.monadrome.parallelinscope.consumer;

import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0091")
class C0091RepeatedAliasAdmissionsContractTest extends DependencyReportFixture {
    @Test // CONTRACT-TDD-004
    void repeatedAdmissionsThroughAliasesKeepOneDirectedPair() {
        ParId source = ParId.of("source");
        ParId target = ParId.of("target");
        ParId alias = ParId.of("target-alias");
        ExecutorService targetExecutor = directExecutor();
        ParRuntime runtime = build(ParRuntime.builder()
                .register(source, directExecutor())
                .register(target, targetExecutor)
                .register(alias, targetExecutor));

        admit(runtime.par(source), runtime.par(target));
        admit(runtime.par(source), runtime.par(alias));
        admit(runtime.par(source), runtime.par(target));

        assertDependencies(runtime.executorDependencyReport(), pair(ids(source), ids(target, alias)));
    }
}
