package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ParRuntimeStats;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0098")
class C0098RuntimeStatisticsConfigurationContractTest {

    /*
     * CONTRACT-TDD-001 / C-0001
     * Preconditions: Runtimes use a caller-owned direct executor; configured
     * names are later mutated and one builder creates two runtimes.
     * Observations: Configuration errors, operation names, and per-runtime
     * task counts for exact and differently cased batch and group names.
     * Expected: Statistics are disabled by default; enabled names are copied,
     * validated, case-sensitive, and independent between runtimes.
     * Uncertainties: Registry lifecycle is outside this core-only test.
     */
    @Test
    void configurationCopiesNamesAndKeepsRuntimeTotalsIndependent() {
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        try {
            ParId id = ParId.of("direct");

            try (ParRuntime disabled =
                    ParRuntime.builder().register(id, executor).defaultPar(id).build()) {
                assertThrows(IllegalStateException.class, () -> assertNotNull(disabled.stats()));
            }

            assertThrows(
                    IllegalArgumentException.class,
                    () -> assertNotNull(ParRuntime.builder().recordStats("same", "same")));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> assertNotNull(ParRuntime.builder().recordStats("")));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> assertNotNull(ParRuntime.builder().recordStats(" ")));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> assertNotNull(ParRuntime.builder().recordStats("other")));
            assertThrows(
                    NullPointerException.class,
                    () -> assertNotNull(ParRuntime.builder().recordStats("valid", null)));
            assertThrows(
                    NullPointerException.class,
                    () -> assertNotNull(ParRuntime.builder().recordStats((String[]) null)));
            assertNotNull(ParRuntime.builder().recordStats("Case", "case"));

            ParRuntime.Builder repeated = ParRuntime.builder().recordStats("first");
            assertThrows(IllegalStateException.class, () -> assertNotNull(repeated.recordStats("second")));

            String[] names = {"Case", "Group"};
            ParRuntime.Builder builder =
                    ParRuntime.builder().register(id, executor).defaultPar(id).recordStats(names);
            names[0] = "changed";

            try (ParRuntime first = builder.build();
                    ParRuntime second = builder.build()) {
                assertEquals(
                        ImmutableSet.of("Case", "Group", "other"), first.stats().operations());
                assertEquals(first.stats().operations(), second.stats().operations());

                assertNotNull(first.defaultPar()
                        .map(
                                Collections.singletonList(1),
                                value -> value,
                                BatchOptions.timeout("Case", Duration.ofSeconds(10))
                                        .parallelism(1)));
                assertEquals(
                        1L,
                        first.stats()
                                .scope("Case", ParRuntimeStats.Kind.BATCH)
                                .confirmed()
                                .successful());
                assertEquals(
                        0L,
                        first.stats()
                                .scope("other", ParRuntimeStats.Kind.BATCH)
                                .confirmed()
                                .successful());
                assertNotNull(first.defaultPar()
                        .map(
                                Collections.singletonList(2),
                                value -> value,
                                BatchOptions.timeout("case", Duration.ofSeconds(10))
                                        .parallelism(1)));
                assertEquals(
                        1L,
                        first.stats()
                                .scope("Case", ParRuntimeStats.Kind.BATCH)
                                .confirmed()
                                .successful());
                assertEquals(
                        1L,
                        first.stats()
                                .scope("other", ParRuntimeStats.Kind.BATCH)
                                .confirmed()
                                .successful());
                assertNotNull(first.group("Group", Duration.ofSeconds(10))
                        .par(TaskKey.<Integer>named("task"), first.defaultPar(), () -> 3)
                        .runAll());
                assertEquals(
                        1L,
                        first.stats()
                                .scope("Group", ParRuntimeStats.Kind.GROUP)
                                .confirmed()
                                .successful());
                assertEquals(
                        0L,
                        first.stats()
                                .scope("other", ParRuntimeStats.Kind.GROUP)
                                .confirmed()
                                .successful());
                assertNotNull(first.group("group", Duration.ofSeconds(10))
                        .par(TaskKey.<Integer>named("task"), first.defaultPar(), () -> 4)
                        .runAll());
                assertEquals(
                        1L,
                        first.stats()
                                .scope("Group", ParRuntimeStats.Kind.GROUP)
                                .confirmed()
                                .successful());
                assertEquals(
                        1L,
                        first.stats()
                                .scope("other", ParRuntimeStats.Kind.GROUP)
                                .confirmed()
                                .successful());

                assertEquals(4L, first.stats().completedScopes());
                assertEquals(
                        1L,
                        first.stats()
                                .scope("Case", ParRuntimeStats.Kind.BATCH)
                                .confirmed()
                                .successful());
                assertEquals(
                        1L,
                        first.stats()
                                .scope("other", ParRuntimeStats.Kind.BATCH)
                                .confirmed()
                                .successful());
                assertEquals(
                        1L,
                        first.stats()
                                .scope("Group", ParRuntimeStats.Kind.GROUP)
                                .confirmed()
                                .successful());
                assertEquals(
                        1L,
                        first.stats()
                                .scope("other", ParRuntimeStats.Kind.GROUP)
                                .confirmed()
                                .successful());
                assertEquals(
                        1L,
                        first.stats()
                                .scope("Case", ParRuntimeStats.Kind.BATCH)
                                .tasks()
                                .successful());
                assertEquals(
                        1L,
                        first.stats()
                                .scope("other", ParRuntimeStats.Kind.BATCH)
                                .tasks()
                                .successful());
                assertEquals(
                        1L,
                        first.stats()
                                .scope("Group", ParRuntimeStats.Kind.GROUP)
                                .tasks()
                                .successful());
                assertEquals(
                        1L,
                        first.stats()
                                .scope("other", ParRuntimeStats.Kind.GROUP)
                                .tasks()
                                .successful());
                assertEquals(0L, second.stats().completedScopes());

                assertNotNull(second.defaultPar()
                        .map(
                                Collections.singletonList(5),
                                value -> value,
                                BatchOptions.timeout("Case", Duration.ofSeconds(10))
                                        .parallelism(1)));
                assertEquals(1L, second.stats().completedScopes());
                assertEquals(
                        1L,
                        second.stats()
                                .scope("Case", ParRuntimeStats.Kind.BATCH)
                                .tasks()
                                .successful());
                assertEquals(4L, first.stats().completedScopes());
            }

            try (ParRuntime unnamed = ParRuntime.builder()
                    .register(id, executor)
                    .defaultPar(id)
                    .recordStats()
                    .build()) {
                assertEquals(ImmutableSet.of("other"), unnamed.stats().operations());
                assertNotNull(unnamed.defaultPar()
                        .map(
                                Collections.singletonList(1),
                                value -> value,
                                BatchOptions.timeout("anything", Duration.ofSeconds(10))
                                        .parallelism(1)));
                assertEquals(
                        1L,
                        unnamed.stats()
                                .scope("other", ParRuntimeStats.Kind.BATCH)
                                .tasks()
                                .successful());
            }

            assertFalse(executor.isShutdown());
        } finally {
            executor.shutdownNow();
        }
    }
}
