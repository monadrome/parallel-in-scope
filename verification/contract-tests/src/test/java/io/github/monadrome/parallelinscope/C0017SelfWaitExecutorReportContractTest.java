package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0017")
class C0017SelfWaitExecutorReportContractTest {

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

    private ExecutorService executor(int threads) {
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        executors.add(executor);
        return executor;
    }

    private ParRuntime track(ParRuntime runtime) {
        runtimes.add(runtime);
        return runtime;
    }

    private static BatchOptions batchOptions(String name) {
        return BatchOptions.timeout(name, Duration.ofSeconds(10));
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
}
