package io.github.monadrome.parallelinscope.consumer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.GroupValues;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeContext;
import io.github.monadrome.parallelinscope.ScopeLocal;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0154")
class C0154TaskBaseReplacementContractTest extends BindingReplacementFixture {
    @Test
    @DisplayName("CONTRACT-TDD-009 task options replace the base after a binding and preserve the original options")
    void replaceTaskBase() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (ParRuntime runtime = runtime(pool)) {
            Object oldToken = new Object();
            Object newToken = new Object();
            Object oldOnly = new Object();
            Object tenantValue = new Object();
            Object importedToken = new Object();
            ScopeContext oldBase = ScopeContext.empty().with(obsolete, oldOnly);
            ScopeContext newBase =
                    ScopeContext.empty().with(tenant, tenantValue).with(token, importedToken);
            TaskOptions original =
                    TaskOptions.inheritTimeout().baseContext(oldBase).binding(token, oldToken);
            TaskOptions revised = original.binding(token, newToken).baseContext(newBase);
            TaskKey<ScopeContext> first = TaskKey.named("revised");
            TaskKey<ScopeContext> second = TaskKey.named("original");
            Par par = runtime.defaultPar();
            GroupValues values = runtime.group("requests", TIMEOUT)
                    .par(first, par, revised, ScopeContext::capture)
                    .par(second, par, original, ScopeContext::capture)
                    .runAll()
                    .valuesOrThrow();
            checkReplacement(
                    java.util.Objects.requireNonNull(values.valueOf(first)),
                    java.util.Objects.requireNonNull(values.valueOf(second)),
                    newToken,
                    tenantValue,
                    oldToken,
                    oldOnly);
            assertThat(newBase.get(token)).isSameAs(importedToken);
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(5, SECONDS)).isTrue();
        }
    }
}

abstract class BindingReplacementFixture {
    static final Duration TIMEOUT = Duration.ofSeconds(20);
    final ScopeLocal<Object> token = ScopeLocal.named("token");
    final ScopeLocal<Object> tenant = ScopeLocal.named("tenant");
    final ScopeLocal<Object> obsolete = ScopeLocal.named("obsolete");

    static ParRuntime runtime(ExecutorService executor) {
        ParId id = ParId.of("worker");
        return ParRuntime.builder().register(id, executor).defaultPar(id).build();
    }

    void checkReplacement(
            ScopeContext after,
            ScopeContext before,
            Object newToken,
            Object tenantValue,
            Object oldToken,
            Object oldOnly) {
        assertThat(after.get(token)).isSameAs(newToken);
        assertThat(after.get(tenant)).isSameAs(tenantValue);
        assertThat(after.contains(obsolete)).isFalse();
        assertThat(before.get(token)).isSameAs(oldToken);
        assertThat(before.get(obsolete)).isSameAs(oldOnly);
        assertThat(before.contains(tenant)).isFalse();
    }
}
