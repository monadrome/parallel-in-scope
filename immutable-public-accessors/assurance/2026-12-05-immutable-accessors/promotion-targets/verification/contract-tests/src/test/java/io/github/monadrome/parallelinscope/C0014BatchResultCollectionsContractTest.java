package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0014")
class C0014BatchResultCollectionsContractTest {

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
}
