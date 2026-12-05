package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.collect.ImmutableMap;
import java.time.Duration;
import java.util.ArrayList;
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

@Tag("C-0016")
class C0016GroupResultMapsContractTest {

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

    private static void assertTerminationKindOrder(Map<TaskTermination.Kind, Integer> counts) {
        List<TaskTermination.Kind> declarationOrder = new ArrayList<TaskTermination.Kind>();
        for (TaskTermination.Kind kind : TaskTermination.Kind.values()) {
            if (counts.containsKey(kind)) {
                declarationOrder.add(kind);
            }
        }
        assertThat(counts.keySet()).containsExactlyElementsOf(declarationOrder);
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
