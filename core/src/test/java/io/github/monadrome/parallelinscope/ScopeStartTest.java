package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.MoreExecutors;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ScopeStartTest {
    private static final ScopeLocal<String> USER = ScopeLocal.named("user");
    private static final ScopeLocal<String> TRACE = ScopeLocal.named("trace");
    private static final Duration LIMIT = Duration.ofSeconds(10);
    private static final ParId POOL = ParId.of("pool");

    private static <S extends ScopeStart<S>> S anonymous(S start) {
        return start.inheritExcept(USER);
    }

    @Test
    void bothDraftsCanExcludeAParentKeyBeforeTheRequestIsKnown() {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, direct).build()) {
            Par par = runtime.par(POOL);
            TaskKey<String> audit = TaskKey.named("audit");
            TaskKey<List<String>> events = TaskKey.named("events");
            GroupStep log = anonymous(runtime.groupInheriting("log"))
                    .par(audit, par, () -> TRACE.get() + "/" + USER.find().orElse("-"));
            MappedBatch<String> export = anonymous(par.batchInheriting("export"))
                    .parallelism(1)
                    .map(
                            Collections.singleton("read"),
                            action -> action + "/" + TRACE.get() + "/"
                                    + USER.find().orElse("-"));

            GroupValues values = runtime.group("request", LIMIT)
                    .binding(USER, "parent")
                    .binding(TRACE, "42")
                    .par(audit, par, () -> log.runAll().valuesOrThrow().valueOf(audit))
                    .par(events, par, () -> export.runAll().valuesOrThrow())
                    .runAll()
                    .valuesOrThrow();
            assertThat(values.valueOf(audit)).isEqualTo("42/-");
            assertThat(values.valueOf(events)).containsExactly("read/42/-");
        } finally {
            direct.shutdownNow();
        }
    }

    @Test
    @SuppressWarnings("NullAway")
    void scopeConfigurationChecksTheOwnerAndLiveStageBeforeItsArguments() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, worker).build()) {
            GroupStart group = runtime.group("log", LIMIT);
            BatchStart batch = runtime.par(POOL).batch("export", LIMIT);
            for (ScopeStart<?> start : Arrays.asList(group, batch)) {
                worker.submit(() -> assertConfigurationUnavailable(start)).get(5, TimeUnit.SECONDS);
                assertThatThrownBy(() -> start.inheritOnly(TRACE, null)).isInstanceOf(NullPointerException.class);
                assertThatThrownBy(() -> start.inheritExcept((ScopeLocal<?>[]) null))
                        .isInstanceOf(NullPointerException.class);
                assertThatThrownBy(() -> start.binding(USER, null)).isInstanceOf(NullPointerException.class);
                assertThatThrownBy(() -> start.baseContext(null)).isInstanceOf(NullPointerException.class);
                assertThat(start.inheritExcept(USER)).isSameAs(start);
                assertThat(start.revokeBindingsOnClose()).isSameAs(start);
            }
            group.runAll().orThrow();
            batch.map(Collections.singleton(1), i -> i).runAll().orThrow();
            assertConfigurationUnavailable(group);
            assertConfigurationUnavailable(batch);
        } finally {
            worker.shutdownNow();
        }
    }

    @SuppressWarnings("NullAway")
    private static void assertConfigurationUnavailable(ScopeStart<?> start) {
        assertThatThrownBy(start::inheritAll).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(start::inheritNone).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> start.inheritOnly((ScopeLocal<?>[]) null)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> start.inheritExcept((ScopeLocal<?>[]) null)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> start.binding(null, "value")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> start.baseContext(null)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(start::revokeBindingsOnClose).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @SuppressWarnings("NullAway")
    void filteringPreservesExplicitBindingsAndTheOriginalOptions() {
        ResolvedBindings parent =
                ResolvedBindings.of(ScopeContext.empty().with(USER, "parent").with(TRACE, "live"));
        TaskOptions member = TaskOptions.timeout(LIMIT).binding(USER, "member");
        BatchOptions batch = BatchOptions.timeout("events", LIMIT).binding(USER, "batch");
        assertThatThrownBy(() -> member.inheritExcept(TRACE, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> batch.inheritExcept(USER, null)).isInstanceOf(NullPointerException.class);
        ScopeContext filteredMember = member.inheritExcept(USER, TRACE)
                .resolveContext(parent, BindingLifetime.DEFAULT)
                .snapshot();
        ScopeContext filteredBatch = batch.inheritOnly()
                .resolveContext(parent, BindingLifetime.DEFAULT)
                .snapshot();
        assertThat(filteredMember.get(USER)).isEqualTo("member");
        assertThat(filteredMember.contains(TRACE)).isFalse();
        assertThat(filteredBatch.get(USER)).isEqualTo("batch");
        assertThat(filteredBatch.contains(TRACE)).isFalse();
        ScopeContext restoredMember = member.inheritNone()
                .inheritAll()
                .resolveContext(parent, BindingLifetime.DEFAULT)
                .snapshot();
        ScopeContext restoredBatch = batch.inheritNone()
                .inheritAll()
                .resolveContext(parent, BindingLifetime.DEFAULT)
                .snapshot();
        assertThat(restoredMember.get(TRACE)).isEqualTo("live");
        assertThat(restoredBatch.get(TRACE)).isEqualTo("live");
        assertThat(member.resolveContext(parent, BindingLifetime.DEFAULT)
                        .snapshot()
                        .get(TRACE))
                .isEqualTo("live");
        assertThat(batch.resolveContext(parent, BindingLifetime.DEFAULT)
                        .snapshot()
                        .get(TRACE))
                .isEqualTo("live");
    }
}
