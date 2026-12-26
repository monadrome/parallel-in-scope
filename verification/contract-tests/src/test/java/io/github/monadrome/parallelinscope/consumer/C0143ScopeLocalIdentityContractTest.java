package io.github.monadrome.parallelinscope.consumer;

import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ScopeContext;
import io.github.monadrome.parallelinscope.ScopeLocal;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.Collections;
import java.util.NoSuchElementException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0143")
class C0143ScopeLocalIdentityContractTest extends ScopedBatchFixture {
    @Test
    void sameNamedKeysKeepDistinctReferencesAfterTaskExit() throws Exception {
        runInRuntime((p, child, pool) -> snapshots(p));
    }

    private static void snapshots(Par p) {
        ScopeLocal<Object> a = ScopeLocal.named("key");
        ScopeLocal<Object> b = ScopeLocal.named("key");
        ScopeLocal<Object> absent = ScopeLocal.named("key");
        Object first = new Object(), second = new Object();
        ScopeContext outside = ScopeContext.capture();
        expect(NoSuchElementException.class, a::get);
        expect(NoSuchElementException.class, () -> outside.get(a));
        check(a.find().orElse(first) == first && outside.orElse(a, first) == first, "fallback");
        check(!a.find().isPresent() && !outside.contains(a), "fallback must leave key absent");
        ScopeContext source = outside.with(a, first).with(b, second);
        ScopeContext selected = source.select(a, absent);
        ScopeContext removed = source.without(a);
        check(!outside.contains(a) && !outside.contains(b), "original empty snapshot");
        check(selected.get(a) == first && !selected.contains(b) && !selected.contains(absent), "selection by identity");
        check(!removed.contains(a) && removed.get(b) == second, "removal by identity");
        check(source.get(a) == first && source.get(b) == second, "source preserved");
        expect(NullPointerException.class, () -> source.orElse(a, null));
        TaskBatchResult<ScopeContext> result = p.batch("snapshot", LIMIT)
                .baseContext(source)
                .map(Collections.singletonList(1), n -> {
                    check(
                            a.get() == first
                                    && b.get() == second
                                    && !absent.find().isPresent(),
                            "local identity");
                    check(a.find().orElse(null) == first && absent.find().orElse(null) == null, "optional fallback");
                    return ScopeContext.capture();
                })
                .runAll();
        ScopeContext saved = result.valuesOrThrow().get(0);
        check(saved.get(a) == first && saved.get(b) == second, "retained references");
        check(!a.find().isPresent() && !b.find().isPresent(), "caller context");
    }
}
