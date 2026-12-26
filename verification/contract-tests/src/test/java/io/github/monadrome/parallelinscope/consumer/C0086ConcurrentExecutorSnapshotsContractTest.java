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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0086")
class C0086ConcurrentExecutorSnapshotsContractTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    // CONTRACT-TDD-003
    @Test
    void reportIsSnapshotOrderedAndAccumulatesConcurrentAdmissionsThroughClose() {
        ParId aId = ParId.of("a");
        ParId aAlias = ParId.of("a-alias");
        ParId bId = ParId.of("b");
        ParId cId = ParId.of("c");
        ParId dId = ParId.of("d");

        ExecutorService aExecutor = Executors.newSingleThreadExecutor();
        ExecutorService bExecutor = Executors.newSingleThreadExecutor();
        ExecutorService cExecutor = Executors.newFixedThreadPool(2);
        ExecutorService dExecutor = MoreExecutors.newDirectExecutorService();
        ParRuntime runtime = ParRuntime.builder()
                .register(aId, aExecutor)
                .register(aAlias, aExecutor)
                .register(bId, bExecutor)
                .register(cId, cExecutor)
                .register(dId, dExecutor)
                .build();

        try {
            Par a = runtime.par(aId);
            Par b = runtime.par(bId);
            Par c = runtime.par(cId);
            Par d = runtime.par(dId);
            ImmutableSet<ParId> aIds = ImmutableSet.of(aId, aAlias);
            ImmutableSet<ParId> bIds = ImmutableSet.of(bId);
            ImmutableSet<ParId> cIds = ImmutableSet.of(cId);
            ImmutableSet<ParId> dIds = ImmutableSet.of(dId);

            nestedMap(a, b);
            ExecutorDependencyReport snapshot = runtime.executorDependencyReport();
            assertThat(snapshot.dependencies())
                    .extracting(ExecutorDependencyReport.Dependency::from, ExecutorDependencyReport.Dependency::to)
                    .containsExactlyInAnyOrder(tuple(aIds, bIds));
            assertThat(snapshot.cyclicComponents()).isEmpty();

            nestedMap(b, a);
            nestedMap(d, d);
            CountDownLatch concurrentCallers = new CountDownLatch(2);
            TaskBatchResult<String> concurrent = c.batch(options("concurrent").parallelism(2))
                    .map(Arrays.asList(a, b), target -> {
                        concurrentCallers.countDown();
                        await(concurrentCallers);
                        return only(target.batch(options("target"))
                                .map(Collections.singletonList("inner"), value -> value)
                                .runAll());
                    })
                    .runAll();
            assertThat(concurrent.valuesOrThrow()).containsExactly("inner", "inner");

            ExecutorDependencyReport report = runtime.executorDependencyReport();
            assertThat(report.dependencies())
                    .extracting(ExecutorDependencyReport.Dependency::from, ExecutorDependencyReport.Dependency::to)
                    .containsExactlyInAnyOrder(
                            tuple(aIds, bIds),
                            tuple(bIds, aIds),
                            tuple(dIds, dIds),
                            tuple(cIds, aIds),
                            tuple(cIds, bIds));
            assertThat(snapshot.dependencies())
                    .extracting(ExecutorDependencyReport.Dependency::from, ExecutorDependencyReport.Dependency::to)
                    .containsExactlyInAnyOrder(tuple(aIds, bIds));
            assertThat(snapshot.cyclicComponents()).isEmpty();

            assertThat(report.cyclicComponents()).hasSize(2);
            ExecutorDependencyReport.Component multi = report.cyclicComponents().get(0);
            assertThat(multi.members()).containsExactly(aIds, bIds);
            assertThat(multi.cycle()).hasSize(2);
            assertThat(multi.cycle()).containsExactlyInAnyOrder(aIds, bIds);
            ExecutorDependencyReport.Component self = report.cyclicComponents().get(1);
            assertThat(self.members()).containsExactly(dIds);
            assertThat(self.cycle()).containsExactly(dIds);

            runtime.close();
            assertThat(runtime.executorDependencyReport().dependencies()).hasSize(5);
            assertThat(runtime.executorDependencyReport().cyclicComponents()).hasSize(2);
            assertThat(aExecutor.isShutdown()).isFalse();
            assertThat(bExecutor.isShutdown()).isFalse();
            assertThat(cExecutor.isShutdown()).isFalse();
            assertThat(dExecutor.isShutdown()).isFalse();
        } finally {
            close(runtime, aExecutor, bExecutor, cExecutor, dExecutor);
        }
    }

    private static BatchOptions options(String name) {
        return BatchOptions.timeout(name, TIMEOUT);
    }

    private static <T> T only(TaskBatchResult<T> result) {
        return result.valuesOrThrow().get(0);
    }

    private static void nestedMap(Par caller, Par selected) {
        String value = only(caller.batch(options("outer"))
                .map(
                        Collections.singletonList("outer"),
                        ignored -> only(selected.batch(options("inner"))
                                .map(Collections.singletonList("inner"), item -> item)
                                .runAll()))
                .runAll());
        assertThat(value).isEqualTo("inner");
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("timed out waiting for test coordination");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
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
