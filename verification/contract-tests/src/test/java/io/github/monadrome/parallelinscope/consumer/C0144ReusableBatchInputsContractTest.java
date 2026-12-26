package io.github.monadrome.parallelinscope.consumer;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ScopeContext;
import io.github.monadrome.parallelinscope.ScopeLocal;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0144")
class C0144ReusableBatchInputsContractTest extends ScopedBatchFixture {
    @Test
    void copiedSelectionsIntersectAtEachParentAdmission() throws Exception {
        runInRuntime((p, child, pool) -> rules(p, child));
    }

    private static void rules(Par p, Par child) {
        ScopeLocal<String> a = ScopeLocal.named("a"), b = ScopeLocal.named("b");
        ScopeLocal<String> c = ScopeLocal.named("c"), d = ScopeLocal.named("d");
        ScopeLocal<?>[] keys = {a, a, d};
        BatchOptions reusable = BatchOptions.timeout("inner", LIMIT)
                .binding(d, "hidden")
                .inheritExcept(a)
                .inheritOnly(b, c, d)
                .inheritOnly(keys)
                .binding(d, "added");
        Arrays.fill(keys, b);
        for (String parent : Arrays.asList("first", "second")) {
            ScopeContext context =
                    ScopeContext.empty().with(a, parent).with(b, "excluded").with(c, "parent");
            List<String> observed = p.batch("outer", LIMIT)
                    .binding(b, "old")
                    .baseContext(context)
                    .map(Collections.singletonList(1), n -> {
                        eq("old", b.get());
                        check(!d.find().isPresent(), "child-only binding");
                        return child.batch(reusable)
                                .map(
                                        Collections.singletonList(n),
                                        i -> a.get()
                                                + b.find().orElse("-")
                                                + c.find().orElse("-")
                                                + d.get())
                                .runAll()
                                .valuesOrThrow()
                                .get(0);
                    })
                    .runAll()
                    .valuesOrThrow();
            eq(Collections.singletonList(parent + "--added"), observed);
        }
    }
}
