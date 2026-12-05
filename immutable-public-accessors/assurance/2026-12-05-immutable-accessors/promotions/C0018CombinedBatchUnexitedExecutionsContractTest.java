package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.collect.ImmutableMap;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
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

@Tag("C-0018")
class C0018CombinedBatchUnexitedExecutionsContractTest {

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
