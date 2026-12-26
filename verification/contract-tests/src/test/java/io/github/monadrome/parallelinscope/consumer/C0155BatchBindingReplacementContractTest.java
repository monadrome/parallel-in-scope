package io.github.monadrome.parallelinscope.consumer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeContext;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0155")
class C0155BatchBindingReplacementContractTest extends BindingReplacementFixture {
    @Test
    @DisplayName("CONTRACT-TDD-010 batch options replace a binding after the base and preserve the original options")
    void replaceBatchBinding() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (ParRuntime runtime = runtime(pool)) {
            Object oldToken = new Object();
            Object newToken = new Object();
            Object oldOnly = new Object();
            Object tenantValue = new Object();
            Object importedToken = new Object();
            ScopeContext oldBase = ScopeContext.empty().with(obsolete, oldOnly);
            ScopeContext newBase =
                    ScopeContext.empty().with(tenant, tenantValue).with(token, importedToken);
            BatchOptions original =
                    BatchOptions.timeout("work", TIMEOUT).baseContext(oldBase).binding(token, oldToken);
            BatchOptions revised = original.baseContext(newBase).binding(token, newToken);
            Par par = runtime.defaultPar();
            ScopeContext after = par.batch(revised)
                    .map(List.of(1), item -> ScopeContext.current())
                    .runAll()
                    .valuesOrThrow()
                    .get(0);
            ScopeContext before = par.batch(original)
                    .map(List.of(1), item -> ScopeContext.current())
                    .runAll()
                    .valuesOrThrow()
                    .get(0);
            checkReplacement(after, before, newToken, tenantValue, oldToken, oldOnly);
            assertThat(newBase.get(token)).isSameAs(importedToken);
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(5, SECONDS)).isTrue();
        }
    }
}
