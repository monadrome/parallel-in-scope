package io.github.monadrome.parallelinscope.consumer;

import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ScopeLocal;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0146")
class C0146InlineBatchInputsContractTest extends ScopedBatchFixture {
    @Test
    void returnAndFailureRestoreTheEnclosingTaskInputs() throws Exception {
        runInRuntime((p, child, pool) -> restore(p, child));
    }

    private static void restore(Par p, Par child) {
        ScopeLocal<String> input = ScopeLocal.named("input");
        List<Integer> one = Collections.singletonList(1);
        List<String> observed = p.batch("parent", LIMIT)
                .binding(input, "parent")
                .map(one, n -> {
                    String value = child.batch("success", LIMIT)
                            .binding(input, "success")
                            .map(one, i -> input.get())
                            .runAll()
                            .valuesOrThrow()
                            .get(0);
                    eq("success", value);
                    eq("parent", input.get());
                    AtomicReference<String> seen = new AtomicReference<>();
                    TaskBatchResult<String> failed = child.batch("failure", LIMIT)
                            .binding(input, "failure")
                            .<Integer, String>map(one, i -> {
                                seen.set(input.get());
                                throw new IllegalArgumentException("fixture failure");
                            })
                            .runAll();
                    check(!failed.termination().successful(), "child failure");
                    eq("failure", seen.get());
                    return input.get();
                })
                .runAll()
                .valuesOrThrow();
        eq(Collections.singletonList("parent"), observed);
        check(!input.find().isPresent(), "outermost exit");
    }
}
