package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

class ScopeContextTest {
    private static final ScopeLocal<String> TENANT = ScopeLocal.named("tenant");
    private static final ScopeLocal<String> TRACE = ScopeLocal.named("trace");
    private static final TaskKey<String> PRICE = TaskKey.named("price");
    private static final TaskKey<String> SUMMARY = TaskKey.named("summary");
    private static final Duration LIMIT = Duration.ofSeconds(10);
    private static final ParId POOL = ParId.of("pool");

    @Test
    void keysHaveIdentityAndProjectionUsesOnlyItsInput() {
        ScopeContext order = ScopeContext.empty().with(TENANT, "shop").with(TRACE, "42");
        ScopeContext audit = order.select(TRACE, TRACE, ScopeLocal.named("absent"));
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
        assertThat(audit.orElse(TENANT, "fallback")).isEqualTo("fallback");
        assertThat(TENANT.find()).isEmpty();
    }

    @Test
    void missingReadsNameOnlyTheRequestedKeyAndPreserveIdentity() {
        ScopeLocal<String> trace = ScopeLocal.named("trace");
        ScopeLocal<String> other = ScopeLocal.named("trace");
        ScopeContext saved = ScopeContext.empty().with(trace, "private-value");
        assertThat(saved.orElse(trace, "missing")).isEqualTo("private-value");
        assertThat(saved.orElse(other, "missing")).isEqualTo("missing");
        assertThat(saved.contains(other)).isFalse();
        assertThatThrownBy(() -> saved.get(other))
                .isInstanceOf(NoSuchElementException.class)
                .hasMessageContaining("trace")
                .hasMessageNotContaining("private-value");
        assertThatThrownBy(trace::get)
                .isInstanceOf(NoSuchElementException.class)
                .hasMessageContaining("trace");
        assertThatThrownBy(() -> ScopeLocal.named("")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ScopeLocal.named("\u2003\u00a0")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ScopeLocal.named(" \t")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @SuppressWarnings("NullAway")
    void rejectsNullAtDeclarationAndLookup() {
        ScopeContext ctx = ScopeContext.empty();
        assertThatThrownBy(() -> ScopeLocal.named(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ctx.with(TRACE, "bound").orElse(TRACE, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ctx.orElse(null, "missing")).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ctx.with(TENANT, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ctx.with(null, "v")).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ctx.select(TENANT, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ctx.select((ScopeLocal<?>[]) null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> TaskOptions.inheritTimeout().inheritOnly(TRACE, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> BatchOptions.inheritTimeout("b").inheritOnly((ScopeLocal<?>[]) null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ctx.get(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ctx.without(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ctx.contains(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> TaskOptions.inheritTimeout().binding(null, "value"))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> TaskOptions.inheritTimeout().baseContext(null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> BatchOptions.inheritTimeout("b").binding(TENANT, null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void inheritOnlyReadsEachGroupAndIgnoresLaterChangesToTheKeyArray() {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ScopeLocal<?>[] keys = {TRACE, TRACE};
        TaskOptions audit = TaskOptions.inheritTimeout().inheritOnly(keys);
        Arrays.fill(keys, TENANT);
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, direct).build()) {
            Par par = runtime.par(POOL);
            for (String trace : Arrays.asList("first", "second")) {
                TaskGroupResult<String> group = runtime.group("order", LIMIT)
                        .binding(TENANT, "shop")
                        .binding(TRACE, trace)
                        .par(PRICE, par, audit, ScopeContextTest::read)
                        .combine(SUMMARY, par, audit, values -> read() + " " + values.valueOf(PRICE))
                        .runAll();
                assertThat(group.terminalValueOrThrow()).isEqualTo("-/" + trace + " -/" + trace);
            }
            assertThat(read()).isEqualTo("-/-");
        } finally {
            direct.shutdownNow();
        }
    }

    @Test
    void sourceSelectionKeepsExplicitGroupBindingsForMemberAndCombine() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, pool).build()) {
            Par par = runtime.par(POOL);
            GroupStart start =
                    runtime.group("audit", LIMIT).binding(TENANT, "private").binding(TRACE, "live");
            pool.submit(() -> assertThatThrownBy(() -> start.inheritOnly(TENANT))
                            .isInstanceOf(IllegalStateException.class))
                    .get(5, TimeUnit.SECONDS);
            String receipt = start.inheritOnly(TRACE)
                    .par(PRICE, par, () -> read() + " " + ScopeContext.empty().orElse(TRACE, "empty"))
                    .combine(SUMMARY, par, values -> values.valueOf(PRICE) + " " + read())
                    .runAll()
                    .terminalValueOrThrow();
            assertThat(receipt).isEqualTo("private/live empty private/live");
            assertThatThrownBy(() -> start.inheritOnly(TENANT)).isInstanceOf(IllegalStateException.class);
            assertThat(pool.submit(ScopeContextTest::read).get(5, TimeUnit.SECONDS))
                    .isEqualTo("-/-");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void theLastSourceChoiceCanRestoreParentKeysWhileKeepingExplicitBindings() {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        BatchOptions policy = BatchOptions.inheritTimeout("audit").inheritExcept(TENANT);
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, direct).build()) {
            Par par = runtime.par(POOL);
            ScopeContext request = ScopeContext.empty().with(TENANT, "original").with(TRACE, "live");
            TaskGroupResult<Void> group = runtime.group("order", LIMIT)
                    .inheritOnly(TRACE)
                    .baseContext(request)
                    .binding(TENANT, "shop")
                    .par(PRICE, par, () -> {
                        String audit = par.batch(policy)
                                .inheritAll()
                                .map(Collections.singleton(1), ignored -> read())
                                .combine(par, values -> read() + " " + values.get(0))
                                .runAll()
                                .terminalValueOrThrow();
                        String isolated = par.batch(policy)
                                .inheritNone()
                                .binding(TENANT, "local")
                                .map(Collections.singleton(1), ignored -> read())
                                .raceK(1)
                                .winnerValuesOrThrow()
                                .get(0);
                        return audit + " " + isolated + " " + read();
                    })
                    .runAll();
            assertThat(group.valuesOrThrow().valueOf(PRICE)).isEqualTo("shop/live shop/live local/- shop/live");
        } finally {
            direct.shutdownNow();
        }
    }

    @Test
    void siblingsAndCombineStartFromGroupInputsEvenOnOneWorker() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, pool).build()) {
            Par par = runtime.par(POOL);
            TaskKey<String> audit = TaskKey.named("audit");
            TaskKey<String> sibling = TaskKey.named("sibling");
            TaskOptions defaults = TaskOptions.inheritTimeout();
            GroupStart start = runtime.group("orders", LIMIT);
            pool.submit(() -> {
                        assertThatThrownBy(() -> start.binding(TRACE, "foreign"))
                                .isInstanceOf(IllegalStateException.class);
                        assertThatThrownBy(() -> start.baseContext(ScopeContext.empty()))
                                .isInstanceOf(IllegalStateException.class);
                    })
                    .get(5, TimeUnit.SECONDS);
            TaskGroupResult<String> result = start.cancelOn(SettableFuture.create())
                    .binding(TRACE, "discard")
                    .baseContext(ScopeContext.empty().with(TENANT, "group"))
                    .binding(TRACE, "42")
                    .par(PRICE, par, defaults.binding(TENANT, "member"), ScopeContextTest::read)
                    .par(sibling, par, defaults, ScopeContextTest::read)
                    .par(
                            audit,
                            par,
                            defaults.binding(TENANT, "local")
                                    .baseContext(ScopeContext.empty())
                                    .binding(TRACE, "audit"),
                            ScopeContextTest::read)
                    .combine(SUMMARY, par, defaults.binding(TRACE, "combine"), values -> read())
                    .runAll();
            assertThat(result.valuesOrThrow().valueOf(PRICE)).isEqualTo("member/42");
            assertThat(result.valuesOrThrow().valueOf(sibling)).isEqualTo("group/42");
            assertThat(result.valuesOrThrow().valueOf(audit)).isEqualTo("local/audit");
            assertThat(result.terminalValueOrThrow()).isEqualTo("group/combine");
            assertThat(pool.submit(ScopeContextTest::read).get(5, TimeUnit.SECONDS))
                    .isEqualTo("-/-");
            // A saved stage must not keep group inputs or member and combine options alive.
            assertThat(start)
                    .extracting("draft")
                    .hasFieldOrPropertyWithValue("settings", ScopeSettings.DEFAULTS)
                    .hasFieldOrPropertyWithValue("members", Collections.emptyList())
                    .hasFieldOrPropertyWithValue("combine", null);
            assertThatThrownBy(() -> start.binding(TRACE, "late")).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> start.baseContext(ScopeContext.empty())).isInstanceOf(IllegalStateException.class);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aSavedGroupStartLetsAllThreeBindingValuesBeCollected() throws Exception {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, direct).build()) {
            GroupStart start = runtime.group("orders", LIMIT);
            List<WeakReference<Object>> probes = runWithDistinctInputs(start, runtime.par(POOL));
            WeakReference<Object> control = probes.get(0);
            List<WeakReference<Object>> inputs = probes.subList(1, probes.size());
            try {
                Awaitility.await().atMost(LIMIT).untilAsserted(() -> {
                    System.gc();
                    // A collection can clear the control while missing older inputs.
                    if (probes.stream().anyMatch(probe -> probe.get() != null)) {
                        for (int i = 0; i < 32; i++) {
                            Reference.reachabilityFence(new byte[256 * 1024]);
                        }
                    }
                    assertThat(control.get()).as("unbound collection control").isNull();
                    assertThat(inputs).extracting(WeakReference::get).containsOnlyNulls();
                });
            } finally {
                Reference.reachabilityFence(start);
            }
        } finally {
            direct.shutdownNow();
        }
    }

    // Keep the inputs and result off the stack while the caller holds the spent stage.
    private static List<WeakReference<Object>> runWithDistinctInputs(GroupStart start, Par par) throws Exception {
        ScopeLocal<Object> key = ScopeLocal.named("input");
        Object control = new Object();
        Object group = new Object();
        Object member = new Object();
        Object combine = new Object();
        TaskKey<Object> first = TaskKey.named("first");
        TaskKey<Object> second = TaskKey.named("second");
        TaskKey<Object> summary = TaskKey.named("summary");
        TaskOptions defaults = TaskOptions.inheritTimeout();
        TaskGroupResult<Object> result = start.binding(key, group)
                .par(first, par, defaults, key::get)
                .par(second, par, defaults.binding(key, member), key::get)
                .combine(summary, par, defaults.binding(key, combine), values -> key.get())
                .runAll();
        assertThat(result.valuesOrThrow().valueOf(first)).isSameAs(group);
        assertThat(result.valuesOrThrow().valueOf(second)).isSameAs(member);
        assertThat(result.terminalValueOrThrow()).isSameAs(combine);
        // The unbound control stays live through the same execution as the three inputs.
        return Arrays.asList(
                new WeakReference<>(control),
                new WeakReference<>(group),
                new WeakReference<>(member),
                new WeakReference<>(combine));
    }

    @Test
    void admissionUsesCurrentParentAndRestoresItAfterAnInlineFailure() {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        TransmittableThreadLocal<String> ttl = new TransmittableThreadLocal<>();
        ttl.set("legacy");
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, direct).build()) {
            Par par = runtime.par(POOL);
            ScopeLocal<String> otherTenant = ScopeLocal.named("tenant");
            GroupStep child = runtime.groupInheriting("child")
                    .binding(TRACE, "child")
                    .par(PRICE, par, () -> {
                        ttl.set("inside");
                        return read();
                    });
            BatchOptions batch = BatchOptions.timeout("batch", LIMIT).binding(TENANT, "batch");
            TaskGroupResult<String> result = runtime.group("outer", LIMIT)
                    .binding(TENANT, "A")
                    .binding(TRACE, "parent")
                    .par(PRICE, par, () -> {
                        assertThat(TENANT.find()).contains("A");
                        assertThat(otherTenant.find()).isEmpty();
                        assertThatThrownBy(otherTenant::get)
                                .isInstanceOf(NoSuchElementException.class)
                                .hasMessageContaining("tenant");
                        assertThat(child.runAll().valuesOrThrow().valueOf(PRICE))
                                .isEqualTo("A/child");
                        assertThat(ttl.get()).isEqualTo("legacy");
                        ScopeContext traceOnly =
                                ScopeContext.capture().select(TRACE).with(TRACE, "saved");
                        assertThat(traceOnly.select(TENANT).contains(TENANT)).isFalse();
                        assertThat(par.batch(batch)
                                        .map(Arrays.asList(1, 2), i -> read())
                                        .runAll()
                                        .valuesOrThrow())
                                .containsExactly("batch/parent", "batch/parent");
                        assertThat(par.batch(batch.baseContext(traceOnly))
                                        .map(Collections.singletonList(1), i -> read())
                                        .runAll()
                                        .valuesOrThrow())
                                .containsExactly("batch/saved");
                        TaskKey<String> failure = TaskKey.named("fail");
                        TaskGroupResult<Void> failed = runtime.group("inner", LIMIT)
                                .baseContext(ScopeContext.empty())
                                .par(failure, par, () -> {
                                    throw new IllegalArgumentException(read() + ttl.get());
                                })
                                .runAll();
                        assertThatThrownBy(failed::valuesOrThrow)
                                .isInstanceOf(IllegalArgumentException.class)
                                .hasMessage("-/-legacy");
                        return read();
                    })
                    .combine(SUMMARY, par, values -> read())
                    .runAll();
            assertThat(result.valuesOrThrow().valueOf(PRICE)).isEqualTo("A/parent");
            assertThat(result.terminalValueOrThrow()).isEqualTo("A/parent");
            assertThat(read()).isEqualTo("-/-");
        } finally {
            ttl.remove();
            direct.shutdownNow();
        }
    }

    @Test
    void batchWindowRaceAndTerminalUseTheAdmittedInputs() {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, pool).build()) {
            Par par = runtime.par(POOL);
            BatchOptions options = BatchOptions.timeout("items", LIMIT)
                    .baseContext(ScopeContext.empty().with(TRACE, "42"))
                    .binding(TENANT, "A")
                    .parallelism(1)
                    .closeGrace(LIMIT)
                    .cancelOn(SettableFuture.create())
                    .joinPolicy(JoinPolicy.FAIL_FAST);
            BatchCombinedResult<ScopeContext, ScopeContext> batch = par.batch(options)
                    .map(Arrays.asList(1, 2), i -> ScopeContext.capture())
                    .combine(par, values -> ScopeContext.capture())
                    .runAll();
            ScopeContext context = java.util.Objects.requireNonNull(batch.terminalValueOrThrow());
            assertThat(context.get(TENANT)).isEqualTo("A");
            assertThat(context.get(TRACE)).isEqualTo("42");
            assertThat(batch.batchResult().valuesOrThrow()).hasSize(2).allSatisfy(element -> {
                assertThat(element.get(TENANT)).isSameAs(context.get(TENANT));
                assertThat(element.get(TRACE)).isSameAs(context.get(TRACE));
            });
            assertThat(par.batch(options.binding(TRACE, "race"))
                            .map(Arrays.asList(1, 2), i -> read())
                            .raceK(1)
                            .winnerValuesOrThrow())
                    .containsExactly("A/race");
            assertThat(par.batch(options)
                            .map(Collections.singletonList(1), i -> read())
                            .runAll()
                            .valuesOrThrow())
                    .containsExactly("A/42");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void adoptedResultDoesNotReplaceTheGroupEnvironment() {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, pool).build()) {
            String value = runtime.group("adopt", LIMIT)
                    .binding(TENANT, "group")
                    .adopt(PRICE, Futures.immediateFuture(read()))
                    .combine(SUMMARY, runtime.par(POOL), values -> values.valueOf(PRICE) + ":" + read())
                    .runAll()
                    .terminalValueOrThrow();
            assertThat(value).isEqualTo("-/-:group/-");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void cancelledTaskRetainsItsOwnBindingsThroughActualExit() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<String> atExit = new AtomicReference<>();
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, pool).build()) {
            TaskFuture<String> task = runtime.par(POOL)
                    .submit(
                            "slow",
                            () -> {
                                try {
                                    entered.countDown();
                                    Uninterruptibles.awaitUninterruptibly(release);
                                    return read();
                                } finally {
                                    atExit.set(read());
                                }
                            },
                            TaskOptions.timeout(LIMIT).binding(TRACE, "slow"));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(task.cancel(true)).isTrue();
            assertThat(task.isDone()).isTrue();
            release.countDown();
            assertThat(pool.submit(ScopeContextTest::read).get(5, TimeUnit.SECONDS))
                    .isEqualTo("-/-");
            assertThat(atExit).hasValue("-/slow");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private static String read() {
        return TENANT.find().orElse("-") + "/" + TRACE.find().orElse("-");
    }
}
