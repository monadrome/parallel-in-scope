package assurance.immutableaccessors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.ExecutorWaitReport;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskExitObservation;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

final class ImmutableAccessorsContractTest {

    private final List<ExecutorService> executors = new ArrayList<ExecutorService>();
    private final List<ParRuntime> runtimes = new ArrayList<ParRuntime>();

    @AfterEach
    void closeResources() {
        for (ParRuntime runtime : runtimes) {
            runtime.close();
        }
        for (ExecutorService executor : executors) {
            executor.shutdownNow();
        }
        for (ExecutorService executor : executors) {
            try {
                executor.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Test
    @DisplayName("CONTRACT-TDD-001 C-001 batch result collections are immutable and ordered")
    void batchResultCollections() throws Exception {
        Par par = newRuntime(executor(2), ParId.of("batch")).defaultPar();
        TaskBatchResult<Integer> result = par.map(
                Arrays.asList(3, 1, 2), value -> value * 10, batchOptions("batch-values"));

        assertImmutableList(result.results(), new ArrayList<ImmediateResult<Integer>>(result.results()));
        assertThat(result.results()).hasSize(3);
        for (int index = 0; index < 3; index++) {
            ImmediateResult<Integer> element = result.results().get(index);
            assertThat(element.successful()).isTrue();
            assertThat(element.valueOrThrow()).isEqualTo(Arrays.asList(3, 1, 2).get(index) * 10);
        }

        assertImmutableMap(result.unexitedExecutions(), new LinkedHashMap<String, Integer>(
                result.unexitedExecutions()));
        assertThat(result.unexitedExecutions().isEmpty())
                .isEqualTo(result.executionExitConfirmed());

        assertImmutableMap(result.terminationKindCounts(),
                Collections.singletonMap(TaskTermination.Kind.SUCCESS, 3));
        assertTerminationKindOrder(result.terminationKindCounts());
        assertThat(total(result.terminationKindCounts())).isEqualTo(3);
    }

    @Test
    @DisplayName("CONTRACT-TDD-002 C-002 nullable batch values remain in unmodifiable Lists")
    void nullableBatchValuesAndCompletions() throws Exception {
        Par par = newRuntime(executor(2), ParId.of("nullable")).defaultPar();
        TaskBatchResult<Integer> result = par.map(
                Arrays.asList(1, 2, 3),
                value -> value == 2 ? null : value * 10,
                batchOptions("nullable-values"));

        List<Integer> values = result.valuesOrThrow();
        assertThat(values).containsExactly(10, null, 30);
        assertListMutationsRejected(values);

        assertThat(result.completions()).hasSize(3);
        for (int index = 0; index < result.completions().size(); index++) {
            TaskExitObservation<Integer> completion = result.completions().get(index);
            if (completion != null) {
                assertThat(completion.taskIndex()).isEqualTo(index);
                assertThat(completion.successful()).isTrue();
            }
        }
        assertThat(result.results().get(1).valueOrThrow()).isNull();
    }

    @Test
    @DisplayName("CONTRACT-TDD-003 C-003 successful race collections and nullable winners")
    void successfulRaceCollections() throws Exception {
        Par par = newRuntime(executor(3), ParId.of("race")).defaultPar();
        BatchRaceResult<Integer> result = par.raceK(
                2, Arrays.asList(1, 2, 3), value -> null, batchOptions("nullable-race"));

        assertImmutableList(result.results(), new ArrayList<ImmediateResult<Integer>>(result.results()));
        assertThat(result.results()).hasSize(3);
        assertImmutableMap(result.unexitedExecutions(), new LinkedHashMap<String, Integer>(
                result.unexitedExecutions()));
        assertThat(result.unexitedExecutions().isEmpty())
                .isEqualTo(result.executionExitConfirmed());

        assertImmutableList(result.winnerIndices(), new ArrayList<Integer>(result.winnerIndices()));
        assertThat(result.winnerIndices()).hasSize(2).doesNotHaveDuplicates();
        assertThat(result.winnerValuesOrThrow()).containsExactly(null, null);
        for (int winner = 0; winner < result.winnerIndices().size(); winner++) {
            int inputIndex = result.winnerIndices().get(winner);
            assertThat(inputIndex).isBetween(0, 2);
            assertThat(result.results().get(inputIndex).successful()).isTrue();
            assertThat(result.winnerValuesOrThrow().get(winner))
                    .isEqualTo(result.results().get(inputIndex).valueOrThrow());
        }
    }

    @Test
    @DisplayName("CONTRACT-TDD-004 C-003 failed race preserves exception semantics")
    void failedRaceExceptionSemantics() {
        Par par = newRuntime(executor(2), ParId.of("failed-race")).defaultPar();
        IllegalStateException unchecked = new IllegalStateException("unchecked failure");
        Exception checked = new Exception("checked failure");

        BatchRaceResult<Integer> uncheckedResult = par.raceK(
                1,
                Arrays.asList(1, 2),
                value -> ImmutableAccessorsContractTest.<Integer, RuntimeException>throwAsUnchecked(
                        unchecked),
                batchOptions("unchecked-race"));
        BatchRaceResult<Integer> checkedResult = par.raceK(
                1,
                Arrays.asList(1, 2),
                value -> ImmutableAccessorsContractTest.<Integer, RuntimeException>throwAsUnchecked(
                        checked),
                batchOptions("checked-race"));

        assertThatThrownBy(uncheckedResult::winnerValuesOrThrow).isSameAs(unchecked);
        assertThatThrownBy(checkedResult::winnerValuesOrThrow)
                .isInstanceOf(CompletionException.class)
                .hasCause(checked);
    }

    @Test
    @DisplayName("CONTRACT-TDD-005 C-004 group result maps exclude combine and retain order")
    void groupResultMaps() throws Exception {
        Par par = newRuntime(executor(2), ParId.of("group")).defaultPar();
        TaskKey<Integer> first = TaskKey.named("first");
        TaskKey<Integer> second = TaskKey.named("second");
        TaskKey<Integer> combine = TaskKey.named("total");

        TaskGroupResult<Integer> result = par.runtime()
                .group("ordered-group", Duration.ofSeconds(10))
                .par(first, par, () -> 2)
                .par(second, par, () -> 3)
                .combine(combine, par, values -> values.valueOf(first) + values.valueOf(second))
                .runAll();

        Map<String, ImmediateResult<?>> expectedResults =
                new LinkedHashMap<String, ImmediateResult<?>>();
        expectedResults.put("first", result.resultOf(first));
        expectedResults.put("second", result.resultOf(second));
        assertImmutableMap(result.results(), expectedResults);
        assertThat(result.results()).doesNotContainKey("total");

        assertImmutableMap(result.members(), new LinkedHashMap<String, TaskExitObservation<?>>(
                result.members()));
        List<String> expectedObservationOrder = new ArrayList<String>(expectedResults.keySet());
        expectedObservationOrder.retainAll(result.members().keySet());
        assertThat(result.members().keySet()).containsExactlyElementsOf(expectedObservationOrder);
        for (Map.Entry<String, TaskExitObservation<?>> member : result.members().entrySet()) {
            assertThat(member.getValue().taskName()).isEqualTo(member.getKey());
        }

        assertImmutableMap(result.unexitedExecutions(), new LinkedHashMap<String, Integer>(
                result.unexitedExecutions()));
        assertThat(result.unexitedExecutions().isEmpty())
                .isEqualTo(result.executionExitConfirmed());
        assertImmutableMap(result.terminationKindCounts(),
                Collections.singletonMap(TaskTermination.Kind.SUCCESS, 3));
        assertTerminationKindOrder(result.terminationKindCounts());
        assertThat(result.terminalResult().valueOrThrow()).isEqualTo(5);
    }

    @Test
    @DisplayName("CONTRACT-TDD-006 C-006 runtime topology exposes immutable registered entries")
    void runtimeTopology() {
        ParId first = ParId.of("first-par");
        ParId second = ParId.of("second-par");
        ParRuntime.Builder builder = ParRuntime.builder()
                .register(first, executor(1))
                .register(second, executor(1));
        ParRuntime runtime = track(builder.build());

        Map<ParId, Par> expected = new LinkedHashMap<ParId, Par>();
        expected.put(first, runtime.par(first));
        expected.put(second, runtime.par(second));
        assertImmutableMap(runtime.pars(), expected);
        assertThat(runtime.pars().get(first)).isSameAs(runtime.par(first));
        assertThat(runtime.pars().get(second)).isSameAs(runtime.par(second));
    }

    @Test
    @DisplayName("CONTRACT-TDD-007 C-007 empty executor wait report uses ImmutableList")
    void emptyExecutorWaitReport() {
        ParRuntime runtime = newRuntime(executor(1), ParId.of("quiet"));

        ImmutableList<ExecutorWaitReport.Component> components =
                runtime.executorWaitReport().cyclicComponents();
        assertImmutableList(components, Collections.<ExecutorWaitReport.Component>emptyList());
        assertThat(components).isEmpty();
    }

    @Test
    @DisplayName("CONTRACT-TDD-008 C-007 self-wait component uses immutable nested collections")
    void selfWaitExecutorReport() {
        ParId io = ParId.of("io");
        ParId alias = ParId.of("io-alias");
        ExecutorService sharedExecutor = executor(2);
        ParRuntime runtime = track(ParRuntime.builder()
                .register(io, sharedExecutor)
                .register(alias, sharedExecutor)
                .build());
        Par par = runtime.par(io);

        TaskBatchResult<Integer> outer = par.map(
                Collections.singletonList(1),
                value -> par.map(
                                Collections.singletonList(2),
                                nested -> nested,
                                batchOptions("nested-self-wait"))
                        .valuesOrThrow()
                        .get(0),
                batchOptions("outer-self-wait"));
        assertThat(outer.valuesOrThrow()).containsExactly(2);

        ImmutableList<ExecutorWaitReport.Component> components =
                runtime.executorWaitReport().cyclicComponents();
        assertThat(components).hasSize(1);
        assertImmutableList(components, new ArrayList<ExecutorWaitReport.Component>(components));
        ExecutorWaitReport.Component component = components.get(0);
        ImmutableSet<ParId> expectedIds = ImmutableSet.of(io, alias);
        assertThat(component.members()).hasSize(1);
        assertThat(component.cycle()).hasSize(1);
        assertImmutableList(component.members(),
                Collections.<ImmutableSet<ParId>>singletonList(expectedIds));
        assertImmutableList(component.cycle(),
                Collections.<ImmutableSet<ParId>>singletonList(expectedIds));
        assertImmutableSet(component.members().get(0), expectedIds);
        assertImmutableSet(component.cycle().get(0), expectedIds);
    }

    @Test
    @DisplayName("CONTRACT-TDD-009 C-009 combined batch exposes immutable unexited executions")
    void combinedBatchUnexitedExecutions() {
        Par par = newRuntime(executor(2), ParId.of("combined")).defaultPar();
        BatchCombinedResult<Integer, Integer> result = par.mapAndCombine(
                Arrays.asList(1, 2, 3),
                value -> value + 1,
                batchOptions("combined-values"),
                par,
                values -> {
                    int sum = 0;
                    for (Integer value : values) {
                        sum += value;
                    }
                    return sum;
                });

        assertThat(result.terminalValueOrThrow()).isEqualTo(9);
        assertImmutableMap(result.unexitedExecutions(), new LinkedHashMap<String, Integer>(
                result.unexitedExecutions()));
        assertThat(result.unexitedExecutions().isEmpty())
                .isEqualTo(result.executionExitConfirmed());
    }

    private ExecutorService executor(int threads) {
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        executors.add(executor);
        return executor;
    }

    private ParRuntime newRuntime(ExecutorService executor, ParId id) {
        return track(ParRuntime.builder().register(id, executor).defaultPar(id).build());
    }

    private ParRuntime track(ParRuntime runtime) {
        runtimes.add(runtime);
        return runtime;
    }

    private static BatchOptions batchOptions(String name) {
        return BatchOptions.timeout(name, Duration.ofSeconds(10));
    }

    private static int total(Map<TaskTermination.Kind, Integer> counts) {
        int total = 0;
        for (Integer count : counts.values()) {
            total += count;
        }
        return total;
    }

    private static void assertTerminationKindOrder(Map<TaskTermination.Kind, Integer> counts) {
        List<TaskTermination.Kind> declarationOrder = new ArrayList<TaskTermination.Kind>();
        for (TaskTermination.Kind kind : TaskTermination.Kind.values()) {
            if (counts.containsKey(kind)) {
                declarationOrder.add(kind);
            }
        }
        assertThat(counts.keySet()).containsExactlyElementsOf(declarationOrder);
    }

    private static void assertImmutableList(List<?> actual, List<?> expected) {
        assertThat(actual).isInstanceOf(ImmutableList.class);
        assertThat(actual).isEqualTo(expected);
        assertThat(actual).doesNotContainNull();
        assertListMutationsRejected(actual);
    }

    private static void assertImmutableSet(Set<?> actual, Set<?> expected) {
        assertThat(actual).isInstanceOf(ImmutableSet.class);
        assertThat(actual).isEqualTo(expected);
        assertThat(actual).doesNotContainNull();
        assertSetMutationsRejected(actual);
    }

    private static void assertImmutableMap(Map<?, ?> actual, Map<?, ?> expected) {
        assertThat(actual).isInstanceOf(ImmutableMap.class);
        assertThat(actual).isEqualTo(expected);
        assertThat(new ArrayList<Object>(actual.keySet()))
                .containsExactlyElementsOf(new ArrayList<Object>(expected.keySet()));
        for (Map.Entry<?, ?> entry : actual.entrySet()) {
            assertThat(entry.getKey()).isNotNull();
            assertThat(entry.getValue()).isNotNull();
        }
        assertMapMutationsRejected(actual);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void assertListMutationsRejected(List<?> list) {
        List before = new ArrayList(list);
        assertThatThrownBy(() -> ((List) list).add(new Object()))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(list::clear).isInstanceOf(UnsupportedOperationException.class);
        if (!list.isEmpty()) {
            assertThatThrownBy(() -> ((List) list).remove(0))
                    .isInstanceOf(UnsupportedOperationException.class);
        }
        assertThat(list).isEqualTo(before);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void assertSetMutationsRejected(Set<?> set) {
        Set before = new java.util.LinkedHashSet(set);
        assertThatThrownBy(() -> ((Set) set).add(new Object()))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(set::clear).isInstanceOf(UnsupportedOperationException.class);
        if (!set.isEmpty()) {
            Object element = set.iterator().next();
            assertThatThrownBy(() -> ((Set) set).remove(element))
                    .isInstanceOf(UnsupportedOperationException.class);
        }
        assertThat(set).isEqualTo(before);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void assertMapMutationsRejected(Map<?, ?> map) {
        Map before = new LinkedHashMap(map);
        assertThatThrownBy(() -> ((Map) map).put("added", "value"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(map::clear).isInstanceOf(UnsupportedOperationException.class);
        if (!map.isEmpty()) {
            Object key = map.keySet().iterator().next();
            assertThatThrownBy(() -> ((Map) map).remove(key))
                    .isInstanceOf(UnsupportedOperationException.class);
        }
        assertThat(map).isEqualTo(before);
    }

    @SuppressWarnings("unchecked")
    private static <R, E extends Throwable> R throwAsUnchecked(Throwable failure) throws E {
        throw (E) failure;
    }
}
