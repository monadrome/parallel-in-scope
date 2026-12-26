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
        return start.without(USER);
    }

    @Test
    void oneHelperRemovesTheUserFromBothDraftsBeforeTheRequestIsKnown() {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, direct).build()) {
            Par par = runtime.par(POOL);
            TaskKey<String> audit = TaskKey.named("audit");
            TaskKey<List<String>> events = TaskKey.named("events");
            GroupStep log = anonymous(runtime.groupInheriting("log").where(USER, "override"))
                    .par(audit, par, () -> TRACE.get() + "/" + USER.orElse("-"));
            MappedBatch<String> export = anonymous(par.batchInheriting("export"))
                    .parallelism(1)
                    .map(Collections.singleton("read"), action -> action + "/" + TRACE.get() + "/" + USER.orElse("-"));

            GroupValues values = runtime.group("request", LIMIT)
                    .where(USER, "parent")
                    .where(TRACE, "42")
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
    void withoutChecksTheOwnerAndLiveStageBeforeTheKey() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, worker).build()) {
            GroupStart group = runtime.group("log", LIMIT);
            BatchStart batch = runtime.par(POOL).batch("export", LIMIT);
            for (ScopeStart<?> start : Arrays.asList(group, batch)) {
                worker.submit(() ->
                                assertThatThrownBy(() -> start.without(null)).isInstanceOf(IllegalStateException.class))
                        .get(5, TimeUnit.SECONDS);
                assertThatThrownBy(() -> start.without(null)).isInstanceOf(NullPointerException.class);
                assertThat(start.without(USER)).isSameAs(start);
            }
            group.runAll().orThrow();
            batch.map(Collections.singleton(1), i -> i).runAll().orThrow();
            assertThatThrownBy(() -> group.without(null)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> batch.without(null)).isInstanceOf(IllegalStateException.class);
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    @SuppressWarnings("NullAway")
    void withoutPreservesTheOriginalOptionsAndRejectsNullImmediately() {
        ScopeContext parent = ScopeContext.empty().with(USER, "parent");
        TaskOptions member = TaskOptions.timeout(LIMIT).where(USER, "member");
        BatchOptions batch = BatchOptions.timeout("events", LIMIT).where(USER, "batch");
        assertThatThrownBy(() -> member.without(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> batch.without(null)).isInstanceOf(NullPointerException.class);
        assertThat(member.without(USER).resolveContext(parent).contains(USER)).isFalse();
        assertThat(batch.without(USER).resolveContext(parent).contains(USER)).isFalse();
        assertThat(member.resolveContext(parent).get(USER)).isEqualTo("member");
        assertThat(batch.resolveContext(parent).get(USER)).isEqualTo("batch");
    }
}
