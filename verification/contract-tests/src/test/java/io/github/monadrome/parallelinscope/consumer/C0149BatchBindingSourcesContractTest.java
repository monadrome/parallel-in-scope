package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.ScopeContext;
import io.github.monadrome.parallelinscope.ScopeLocal;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0149")
class C0149BatchBindingSourcesContractTest extends BindingContractFixture {
    @Test
    void batchUsesImmediateTaskAndSharesOneResolutionWithCombine() {
        ScopeLocal<?>[] deny = {c, c, d};
        BatchOptions source = BatchOptions.inheritTimeout("mapped")
                .binding(a, x)
                .inheritNone()
                .inheritExcept(deny);
        BatchOptions detached =
                source.binding(a, z).baseContext(ScopeContext.empty().with(d, y));
        deny[0] = deny[1] = b;
        runtime.group("outer", LIMIT)
                .binding(b, x)
                .binding(c, z)
                .par(
                        TaskKey.<Boolean>named("mapperHost"),
                        parent,
                        TaskOptions.inheritTimeout().binding(b, y),
                        () -> {
                            ScopeContext result = java.util.Objects.requireNonNull(child.batch(source)
                                    .map(List.of(1, 2), i -> {
                                        live(a, x);
                                        live(b, y);
                                        missing(c);
                                        missing(d);
                                        return ScopeContext.capture();
                                    })
                                    .combine(child, inputs -> {
                                        assertEquals(2, inputs.size());
                                        for (ScopeContext item : inputs) assertSame(y, item.get(b));
                                        live(a, x);
                                        live(b, y);
                                        missing(c);
                                        return ScopeContext.capture();
                                    })
                                    .runAll()
                                    .terminalValueOrThrow());
                            assertSame(y, result.get(b));
                            ScopeContext snapshot = child.batch(detached)
                                    .map(List.of(1), i -> {
                                        missing(b);
                                        missing(c);
                                        return ScopeContext.capture();
                                    })
                                    .runAll()
                                    .valuesOrThrow()
                                    .get(0);
                            assertSame(z, snapshot.get(a));
                            assertSame(y, snapshot.get(d));
                            return true;
                        })
                .runAll()
                .orThrow();
    }
}
