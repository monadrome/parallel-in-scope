package io.github.monadrome.parallelinscope.consumer;

import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0090")
class C0090UnregisteredEqualCallerContractTest extends DependencyReportFixture {
    @Test // CONTRACT-TDD-003
    void targetRuntimeOmitsAnUnregisteredCallingExecutor() {
        ParId source = ParId.of("same-logical-id");
        ParId target = ParId.of("target");
        ParRuntime caller = build(ParRuntime.builder().register(source, equalDirectExecutor()));
        ParRuntime receiver = build(
                ParRuntime.builder().register(source, equalDirectExecutor()).register(target, directExecutor()));

        admit(caller.par(source), receiver.par(target));

        assertDependencies(receiver.executorDependencyReport());
    }
}
