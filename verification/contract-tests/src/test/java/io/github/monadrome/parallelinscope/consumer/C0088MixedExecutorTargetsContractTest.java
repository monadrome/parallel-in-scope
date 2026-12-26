package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.ExecutorDependencyReport;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0088")
class C0088MixedExecutorTargetsContractTest {
    @Test
    @DisplayName("CONTRACT-TDD-005")
    public void mixedTargetAdmissionPreservesEarlierPairsAndSnapshot() {
        ParId caller = ParId.of("caller");
        ParId callerAlias = ParId.of("caller-alias");
        ParId known = ParId.of("known");
        ParId knownAlias = ParId.of("known-alias");
        ParId firstNew = ParId.of("first-new");
        ParId secondNew = ParId.of("second-new");
        ExecutorService callerExecutor = Executors.newSingleThreadExecutor();
        ExecutorService knownExecutor = Executors.newSingleThreadExecutor();
        ExecutorService firstNewExecutor = Executors.newSingleThreadExecutor();
        ExecutorService secondNewExecutor = Executors.newSingleThreadExecutor();
        ParRuntime runtime = ParRuntime.builder()
                .register(caller, callerExecutor)
                .register(callerAlias, callerExecutor)
                .register(known, knownExecutor)
                .register(knownAlias, knownExecutor)
                .register(firstNew, firstNewExecutor)
                .register(secondNew, secondNewExecutor)
                .build();

        Duration timeout = Duration.ofSeconds(10);
        Tuple prior = tuple(Set.of(caller, callerAlias), Set.of(known, knownAlias));
        Tuple other = tuple(Set.of(firstNew), Set.of(known, knownAlias));
        Queue<ExecutorDependencyReport> during = new ConcurrentLinkedQueue<>();
        ExecutorDependencyReport before;
        ExecutorDependencyReport after;
        try {
            Par target = runtime.par(known);
            for (ParId source : List.of(caller, firstNew)) {
                assertEquals(
                        List.of(List.of(1)),
                        runtime.par(source)
                                .batch(BatchOptions.timeout("seed-" + source.value(), timeout))
                                .map(
                                        List.of(1),
                                        value -> target.batch(BatchOptions.inheritTimeout("seed-target"))
                                                .map(List.of(value), item -> item)
                                                .runAll()
                                                .valuesOrThrow())
                                .runAll()
                                .valuesOrThrow());
            }
            before = runtime.executorDependencyReport();
            assertPairs(before, prior, other);

            Callable<Integer> observe = () -> {
                during.add(runtime.executorDependencyReport());
                return 1;
            };
            assertEquals(
                    List.of(3),
                    runtime.par(callerAlias)
                            .batch(BatchOptions.timeout("expand-caller", timeout))
                            .map(
                                    List.of(1),
                                    ignored -> runtime.groupInheriting("expand")
                                            .par(TaskKey.named("known"), runtime.par(knownAlias), observe)
                                            .par(TaskKey.named("first-new"), runtime.par(firstNew), observe)
                                            .par(TaskKey.named("second-new"), runtime.par(secondNew), observe)
                                            .runAll()
                                            .orThrow()
                                            .results()
                                            .size())
                            .runAll()
                            .valuesOrThrow());
            after = runtime.executorDependencyReport();
        } finally {
            runtime.close();
            for (ExecutorService executor :
                    List.of(callerExecutor, knownExecutor, firstNewExecutor, secondNewExecutor)) {
                executor.shutdownNow();
            }
        }

        assertPairs(before, prior, other);
        assertThat(during).hasSize(3);
        during.add(after);
        for (ExecutorDependencyReport report : during) {
            assertPairs(
                    report,
                    prior,
                    other,
                    tuple(Set.of(caller, callerAlias), Set.of(firstNew)),
                    tuple(Set.of(caller, callerAlias), Set.of(secondNew)));
        }
    }

    private static void assertPairs(ExecutorDependencyReport report, Tuple... expected) {
        assertThat(report.dependencies())
                .extracting(ExecutorDependencyReport.Dependency::from, ExecutorDependencyReport.Dependency::to)
                .containsExactlyInAnyOrder(expected);
    }
}
