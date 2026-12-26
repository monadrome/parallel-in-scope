package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.ExecutorDependencyReport;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0084")
class C0084NestedExecutorAliasesContractTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    // CONTRACT-TDD-001
    @Test
    void nestedCallsPublishReferencePairsOnceWithAllAliases() {
        ParId callerId = ParId.of("caller");
        ParId callerAlias = ParId.of("caller-alias");
        ParId directId = ParId.of("direct");
        ParId directAlias = ParId.of("direct-alias");
        ParId handoffId = ParId.of("handoff");
        ParId opaqueId = ParId.of("opaque");

        ExecutorService caller = MoreExecutors.newDirectExecutorService();
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ExecutorService handoff =
                new ThreadPoolExecutor(0, 1, 0L, TimeUnit.MILLISECONDS, new SynchronousQueue<Runnable>());
        ExecutorService opaque = Executors.unconfigurableExecutorService(Executors.newSingleThreadExecutor());
        ParRuntime runtime = ParRuntime.builder()
                .register(callerId, caller)
                .register(callerAlias, caller)
                .register(directId, direct)
                .register(directAlias, direct)
                .register(handoffId, handoff)
                .register(opaqueId, opaque)
                .build();

        try {
            Par callerPar = runtime.par(callerId);
            Par directPar = runtime.par(directId);
            Par handoffPar = runtime.par(handoffId);
            Par opaquePar = runtime.par(opaqueId);

            assertThat(C0084NestedExecutorAliasesContractTest.<String>only(directPar
                            .batch(options("top"))
                            .map(Collections.singletonList("top"), value -> value)
                            .runAll()))
                    .isEqualTo("top");
            assertThat(runtime.executorDependencyReport().dependencies()).isEmpty();

            AtomicBoolean combineRan = new AtomicBoolean();
            TaskBatchResult<List<Object>> result = callerPar
                    .batch(options("outer"))
                    .map(Collections.singletonList("outer"), ignored -> {
                        String first = only(directPar
                                .batch(options("direct-1"))
                                .map(Collections.singletonList("direct-1"), value -> value)
                                .runAll());
                        String second = only(directPar
                                .batch(options("direct-2"))
                                .map(Collections.singletonList("direct-2"), value -> value)
                                .runAll());
                        Object combined = handoffPar
                                .batch(options("handoff"))
                                .map(Collections.singletonList("handoff"), value -> value)
                                .combine(directPar, values -> {
                                    combineRan.set(true);
                                    return values.get(0) + "-combined";
                                })
                                .runAll();
                        Object raced = opaquePar
                                .batch(options("opaque"))
                                .map(Collections.singletonList("opaque"), value -> value)
                                .raceK(1);
                        return Arrays.asList(first, second, combined, raced);
                    })
                    .runAll();

            List<Object> values = result.valuesOrThrow().get(0);
            assertThat(values.get(0)).isEqualTo("direct-1");
            assertThat(values.get(1)).isEqualTo("direct-2");
            assertThat(values.get(2)).isNotNull();
            assertThat(values.get(3)).isNotNull();
            assertThat(combineRan.get()).isTrue();
            assertThat(runtime.executorDependencyReport().dependencies())
                    .extracting(ExecutorDependencyReport.Dependency::from, ExecutorDependencyReport.Dependency::to)
                    .containsExactlyInAnyOrder(
                            tuple(ImmutableSet.of(callerId, callerAlias), ImmutableSet.of(directId, directAlias)),
                            tuple(ImmutableSet.of(callerId, callerAlias), ImmutableSet.of(handoffId)),
                            tuple(ImmutableSet.of(callerId, callerAlias), ImmutableSet.of(opaqueId)));
        } finally {
            close(runtime, caller, direct, handoff, opaque);
        }
    }

    private static BatchOptions options(String name) {
        return BatchOptions.timeout(name, TIMEOUT);
    }

    private static <T> T only(TaskBatchResult<T> result) {
        return result.valuesOrThrow().get(0);
    }

    private static void close(ParRuntime runtime, ExecutorService... executors) {
        runtime.close();
        try {
            runtime.awaitQuiescence(TIMEOUT);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
        for (ExecutorService executor : executors) {
            executor.shutdownNow();
        }
        for (ExecutorService executor : executors) {
            try {
                executor.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
