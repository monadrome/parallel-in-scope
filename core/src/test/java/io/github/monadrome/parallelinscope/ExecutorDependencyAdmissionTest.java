package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.collect.ImmutableSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Dependencies observed by the runtime across nested public calls. */
class ExecutorDependencyAdmissionTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final List<ExecutorService> pools = new ArrayList<>();
    private final List<ParRuntime> runtimes = new ArrayList<>();

    @AfterEach
    void shutDown() {
        for (ParRuntime runtime : runtimes) {
            runtime.close();
        }
        for (ExecutorService pool : pools) {
            pool.shutdownNow();
        }
    }

    private ExecutorService buffering() {
        ExecutorService pool = new ThreadPoolExecutor(4, 4, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(64));
        pools.add(pool);
        return pool;
    }

    private ExecutorService handoff() {
        ExecutorService pool = new ThreadPoolExecutor(4, 4, 0L, TimeUnit.MILLISECONDS, new SynchronousQueue<>());
        pools.add(pool);
        return pool;
    }

    private ParRuntime runtime(Object... idsAndPools) {
        ParRuntime.Builder builder = ParRuntime.builder();
        for (int index = 0; index < idsAndPools.length; index += 2) {
            builder.register(ParId.of((String) idsAndPools[index]), (ExecutorService) idsAndPools[index + 1]);
        }
        ParRuntime runtime = builder.build();
        runtimes.add(runtime);
        return runtime;
    }

    private static List<ImmutableSet<ParId>> ids(String... names) {
        List<ImmutableSet<ParId>> ids = new ArrayList<>();
        for (String name : names) {
            ids.add(ImmutableSet.of(ParId.of(name)));
        }
        return ids;
    }

    private static List<Integer> nested(ParRuntime runtime, String outer, String inner) {
        return runtime.par(ParId.of(outer))
                .batch("outer", TIMEOUT)
                .map(
                        Arrays.asList(1, 2),
                        value -> runtime.par(ParId.of(inner))
                                .batchInheriting("inner")
                                .map(Arrays.asList(value), item -> item + 1)
                                .runAll()
                                .valuesOrThrow()
                                .get(0))
                .runAll()
                .valuesOrThrow();
    }

    @Test
    void aTopLevelMapRecordsNoWait() {
        ParRuntime runtime = runtime("io", buffering());

        TaskBatchResult<?> unused = runtime.par(ParId.of("io"))
                .batch("top", TIMEOUT)
                .map(Arrays.asList(1, 2), value -> value)
                .runAll();

        assertThat(runtime.executorDependencyReport().cyclicComponents()).isEmpty();
        assertThat(runtime.executorDependencyReport().dependencies()).isEmpty();
    }

    @Test
    void aNestedMapOnTheSamePoolIsAnExecutorSelfLoop() {
        ParRuntime runtime = runtime("io", buffering());

        assertThat(nested(runtime, "io", "io")).containsExactly(2, 3);

        List<ExecutorDependencyReport.Component> cycles =
                runtime.executorDependencyReport().cyclicComponents();
        assertThat(cycles).hasSize(1);
        assertThat(cycles.get(0).cycle()).containsExactlyElementsOf(ids("io"));
        assertThat(cycles.get(0).toString()).isEqualTo("Component[members=1, cycle=1]");
        assertThat(runtime.executorDependencyReport().dependencies())
                .singleElement()
                .satisfies(edge -> {
                    assertThat(edge.from()).containsExactly(ParId.of("io"));
                    assertThat(edge.to()).isEqualTo(edge.from());
                });
    }

    @Test
    void aNestedMapOnAHandoffPoolRecordsTheSelectedExecutor() {
        ParRuntime runtime = runtime("direct", handoff());

        assertThat(nested(runtime, "direct", "direct")).containsExactly(2, 3);

        assertThat(runtime.executorDependencyReport().cyclicComponents()).hasSize(1);
        assertThat(runtime.executorDependencyReport().dependencies()).hasSize(1);
    }

    @Test
    void waitsFromTwoUnrelatedCallsFormOneCrossRequestCycle() {
        ParRuntime runtime = runtime("a", buffering(), "b", buffering());

        nested(runtime, "a", "b");
        assertThat(runtime.executorDependencyReport().cyclicComponents()).isEmpty();
        nested(runtime, "b", "a");

        List<ExecutorDependencyReport.Component> cycles =
                runtime.executorDependencyReport().cyclicComponents();
        assertThat(cycles).hasSize(1);
        assertThat(cycles.get(0).members()).containsExactlyElementsOf(ids("a", "b"));
    }

    @Test
    void aNestedUnstructuredSubmitOnTheSamePoolIsAnExecutorSelfLoop() throws Exception {
        ParRuntime runtime = runtime("io", buffering());

        TaskFuture<Integer> outer = runtime.par(ParId.of("io"))
                .submit(
                        "outer",
                        () -> {
                            TaskFuture<Integer> inner =
                                    runtime.par(ParId.of("io")).submit("inner", () -> 7, TaskOptions.inheritTimeout());
                            return inner.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                        },
                        TaskOptions.timeout(TIMEOUT));

        assertThat(outer.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isEqualTo(7);

        List<ExecutorDependencyReport.Component> cycles =
                runtime.executorDependencyReport().cyclicComponents();
        assertThat(cycles).hasSize(1);
        assertThat(cycles.get(0).cycle()).containsExactlyElementsOf(ids("io"));
    }

    @Test
    void aNestedCombineOnTheCallersPoolIsASelfLoopButTheBatchFeedingItIsNot() {
        ParRuntime runtime = runtime("caller", buffering(), "batch", buffering());

        List<Integer> totals = runtime.par(ParId.of("caller"))
                .batch("outer", TIMEOUT)
                .map(
                        Arrays.asList(1),
                        ignored -> runtime.par(ParId.of("batch"))
                                .batchInheriting("batch")
                                .map(Arrays.asList(1, 2), value -> value)
                                .combine(
                                        runtime.par(ParId.of("caller")),
                                        values -> Objects.requireNonNull(values).size())
                                .runAll()
                                .terminalValueOrThrow())
                .runAll()
                .valuesOrThrow();

        assertThat(totals).containsExactly(2);
        List<ExecutorDependencyReport.Component> cycles =
                runtime.executorDependencyReport().cyclicComponents();
        assertThat(cycles).hasSize(1);
        assertThat(cycles.get(0).cycle()).containsExactlyElementsOf(ids("caller"));
    }

    @Test
    void aNestedGroupWaitsOnEveryMemberAndItsCombine() {
        ParRuntime runtime = runtime("caller", buffering(), "members", buffering(), "combine", buffering());
        TaskKey<Integer> left = TaskKey.named("left");
        TaskKey<Integer> right = TaskKey.named("right");
        TaskKey<Integer> sum = TaskKey.named("sum");

        List<@Nullable Integer> sums = runtime.par(ParId.of("caller"))
                .batch("outer", TIMEOUT)
                .map(
                        Arrays.asList(1),
                        ignored -> runtime.groupInheriting("group")
                                .par(left, runtime.par(ParId.of("members")), () -> 1)
                                .par(right, runtime.par(ParId.of("caller")), () -> 2)
                                .combineValues(sum, runtime.par(ParId.of("combine")), values -> 3)
                                .runAll()
                                .terminalValueOrThrow())
                .runAll()
                .valuesOrThrow();
        assertThat(sums).containsExactly(3);
        assertThat(runtime.executorDependencyReport().cyclicComponents()).hasSize(1);
        assertThat(runtime.executorDependencyReport().cyclicComponents().get(0).cycle())
                .containsExactlyElementsOf(ids("caller"));

        nested(runtime, "members", "caller");
        nested(runtime, "combine", "caller");
        List<ExecutorDependencyReport.Component> cycles =
                runtime.executorDependencyReport().cyclicComponents();
        assertThat(cycles).hasSize(1);
        assertThat(cycles.get(0).members()).containsExactlyElementsOf(ids("caller", "members", "combine"));
    }

    @Test
    void aTopLevelGroupRecordsNoWait() {
        ParRuntime runtime = runtime("io", buffering());
        TaskKey<Integer> only = TaskKey.named("only");

        TaskGroupResult<Void> result = runtime.group("top", TIMEOUT)
                .par(only, runtime.par(ParId.of("io")), () -> 1)
                .runAll();

        TerminationAssertions.assertScopeSucceeded(result.termination());
        assertThat(runtime.executorDependencyReport().cyclicComponents()).isEmpty();
        assertThat(runtime.executorDependencyReport().dependencies()).isEmpty();
    }

    @Test
    void aCallerOnAnotherRuntimesPoolIsOutsideThisRuntimesGraph() {
        ParRuntime outer = runtime("outer", buffering());
        ParRuntime inner = runtime("inner", buffering());

        outer.par(ParId.of("outer"))
                .batch("outer", TIMEOUT)
                .map(
                        Arrays.asList(1),
                        value -> inner.par(ParId.of("inner"))
                                .batchInheriting("inner")
                                .map(
                                        Arrays.asList(value),
                                        item -> inner.par(ParId.of("inner"))
                                                .batchInheriting("deep")
                                                .map(Arrays.asList(item), x -> x)
                                                .runAll()
                                                .valuesOrThrow()
                                                .get(0))
                                .runAll()
                                .valuesOrThrow()
                                .get(0))
                .runAll()
                .valuesOrThrow();

        assertThat(outer.executorDependencyReport().dependencies()).isEmpty();
        assertThat(inner.executorDependencyReport().dependencies())
                .singleElement()
                .satisfies(edge -> {
                    assertThat(edge.from()).containsExactly(ParId.of("inner"));
                    assertThat(edge.to()).containsExactly(ParId.of("inner"));
                });
        assertThat(outer.executorDependencyReport().cyclicComponents()).isEmpty();
        assertThat(inner.executorDependencyReport().cyclicComponents()).hasSize(1);
        assertThat(inner.executorDependencyReport().cyclicComponents().get(0).cycle())
                .containsExactlyElementsOf(ids("inner"));
    }

    @Test
    void sharedCallerIsIdentifiedByItsRegistrationInTheReceivingRuntime() {
        ExecutorService shared = buffering();
        ParRuntime outer = runtime("outer", shared);
        ParRuntime inner = runtime("caller", shared, "target", buffering());

        List<Integer> values = outer.par(ParId.of("outer"))
                .batch("outer", TIMEOUT)
                .map(
                        Arrays.asList(1),
                        value -> inner.par(ParId.of("target"))
                                .batchInheriting("inner")
                                .map(Arrays.asList(value), x -> x)
                                .runAll()
                                .valuesOrThrow()
                                .get(0))
                .runAll()
                .valuesOrThrow();

        assertThat(values).containsExactly(1);
        assertThat(outer.executorDependencyReport().dependencies()).isEmpty();
        assertThat(inner.executorDependencyReport().dependencies())
                .singleElement()
                .satisfies(edge -> {
                    assertThat(edge.from()).containsExactly(ParId.of("caller"));
                    assertThat(edge.to()).containsExactly(ParId.of("target"));
                });
        assertThat(inner.executorDependencyReport().cyclicComponents()).isEmpty();
    }

    @Test
    void aPoolRegisteredUnderTwoIdsIsOneExecutorCarryingBothIds() {
        ExecutorService shared = buffering();
        ParRuntime runtime = runtime("orders", shared, "billing", shared);

        nested(runtime, "orders", "billing");

        List<ExecutorDependencyReport.Component> cycles =
                runtime.executorDependencyReport().cyclicComponents();
        assertThat(cycles).hasSize(1);
        assertThat(cycles.get(0).cycle()).containsExactly(ImmutableSet.of(ParId.of("orders"), ParId.of("billing")));
    }

    @Test
    void anInlineCycleCanBeInspectedAfterCloseWithoutLogging() throws Exception {
        ExecutorService direct = com.google.common.util.concurrent.MoreExecutors.newDirectExecutorService();
        pools.add(direct);
        List<Runnable> announcements = new ArrayList<>();
        try (ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("direct"), direct)
                .announcements(announcements::add)
                .build()) {
            assertThat(nested(runtime, "direct", "direct")).containsExactly(2, 3);
            ExecutorDependencyReport snapshot = runtime.executorDependencyReport();
            runtime.close();
            assertThat(runtime.executorDependencyReport()).isSameAs(snapshot);
            assertThat(snapshot.dependencies()).hasSize(1);
            assertThat(snapshot.cyclicComponents()).hasSize(1);
            assertThat(announcements).isEmpty();
        }
    }

    @Test
    void aSkippedCombineStillContributesItsSelectedExecutor() {
        ParRuntime runtime = runtime("caller", buffering(), "batch", buffering());
        Par caller = runtime.par(ParId.of("caller"));
        AtomicInteger combines = new AtomicInteger();
        List<Boolean> outcomes = caller.batch("outer", TIMEOUT)
                .map(
                        Arrays.asList(1),
                        value -> runtime.par(ParId.of("batch"))
                                .batchInheriting("batch")
                                .map(Arrays.asList(value), ignored -> {
                                    throw new IllegalStateException("element");
                                })
                                .combine(caller, values -> combines.incrementAndGet())
                                .runAll()
                                .terminalResult()
                                .successful())
                .runAll()
                .valuesOrThrow();

        assertThat(outcomes).containsExactly(false);
        assertThat(combines).hasValue(0);
        ExecutorDependencyReport snapshot = runtime.executorDependencyReport();
        assertThat(snapshot.dependencies())
                .extracting(ExecutorDependencyReport.Dependency::from)
                .containsOnly(ImmutableSet.of(ParId.of("caller")));
        assertThat(snapshot.dependencies())
                .extracting(ExecutorDependencyReport.Dependency::to)
                .containsExactlyInAnyOrderElementsOf(ids("caller", "batch"));
        assertThat(snapshot.cyclicComponents())
                .singleElement()
                .satisfies(component -> assertThat(component.cycle()).containsExactlyElementsOf(ids("caller")));
    }

    @Test
    void admissionDoesNotInspectTheQueue() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(4, 4, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>()) {
            @Override
            public java.util.concurrent.BlockingQueue<Runnable> getQueue() {
                throw new AssertionError("queue inspection");
            }
        };
        pools.add(pool);
        ParRuntime runtime = runtime("pool", pool);

        assertThat(nested(runtime, "pool", "pool")).containsExactly(2, 3);
        assertThat(runtime.executorDependencyReport().dependencies()).hasSize(1);
    }
}
