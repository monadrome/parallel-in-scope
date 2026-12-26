package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.NoSuchElementException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

class ScopeContextTest {
    private static final ScopeLocal<String> TENANT = ScopeLocal.create();
    private static final ScopeLocal<String> TRACE = ScopeLocal.create();
    private static final Duration LIMIT = Duration.ofSeconds(10);
    private static final ParId POOL = ParId.of("pool");

    @Test
    void keysHaveIdentityAndProjectionUsesOnlyItsInput() {
        ScopeContext order = ScopeContext.empty().with(TENANT, "shop").with(TRACE, "42");
        ScopeContext audit = order.select(TRACE, TRACE, ScopeLocal.create());
        assertThat(audit.get(TRACE)).isEqualTo("42");
        assertThat(audit.contains(TENANT)).isFalse();
        assertThat(audit.select(TRACE, TENANT).contains(TENANT)).isFalse();
        assertThat(order.without(TRACE).get(TENANT)).isEqualTo("shop");
        assertThat(order.without(TENANT).contains(TENANT)).isFalse();
        assertThat(audit.without(TENANT).get(TRACE)).isEqualTo("42");
        assertThat(order.select().contains(TRACE)).isFalse();
        assertThat(order.with(TRACE, "43").get(TRACE)).isEqualTo("43");
        assertThat(order.get(TRACE)).isEqualTo("42");
        assertThatThrownBy(() -> audit.get(TENANT)).isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(TENANT::get).isInstanceOf(NoSuchElementException.class);
        assertThat(TENANT.orElse("fallback")).isEqualTo("fallback");
        assertThat(TENANT.bound()).isFalse();
    }

    @Test
    @SuppressWarnings("NullAway")
    void rejectsNullAtDeclarationAndLookup() {
        ScopeContext ctx = ScopeContext.empty();
        assertThatThrownBy(() -> ctx.with(TENANT, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ctx.with(null, "v")).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ctx.select(TENANT, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ctx.select((ScopeLocal<?>[]) null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ctx.get(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ctx.without(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ctx.contains(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> TENANT.orElse(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> BatchOptions.inheritTimeout("b").where(TENANT, null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void batchWindowRaceAndTerminalUseTheAdmittedInputs() {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, pool).build()) {
            Par par = runtime.par(POOL);
            BatchOptions options = BatchOptions.timeout("items", LIMIT)
                    .context(ScopeContext.empty().with(TRACE, "42"))
                    .where(TENANT, "A")
                    .parallelism(1)
                    .closeGrace(LIMIT)
                    .cancelOn(SettableFuture.create())
                    .joinPolicy(JoinPolicy.FAIL_FAST);
            BatchCombinedResult<ScopeContext, ScopeContext> batch = par.mapAndCombine(
                    Arrays.asList(1, 2), i -> ScopeContext.current(), options, par, values -> ScopeContext.current());
            ScopeContext context = java.util.Objects.requireNonNull(batch.terminalValueOrThrow());
            assertThat(context.get(TENANT)).isEqualTo("A");
            assertThat(context.get(TRACE)).isEqualTo("42");
            assertThat(batch.batchResult().valuesOrThrow()).containsExactly(context, context);
            assertThat(par.raceK(1, Arrays.asList(1, 2), i -> read(), options.where(TRACE, "race"))
                            .winnerValuesOrThrow())
                    .containsExactly("A/race");
            assertThat(par.map(Collections.singletonList(1), i -> read(), options)
                            .valuesOrThrow())
                    .containsExactly("A/42");
        } finally {
            pool.shutdownNow();
        }
    }

    private static String read() {
        return TENANT.orElse("-") + "/" + TRACE.orElse("-");
    }
}
