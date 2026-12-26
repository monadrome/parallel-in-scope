package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ParRuntimeStats;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0099")
class C0099RuntimeStatisticsFreezeContractTest {

    /*
     * CONTRACT-TDD-002 / C-0002
     * Preconditions: A direct executor runs sequential batches; a mapper fails
     * under AWAIT_ALL, and a later mapper invokes another batch.
     * Observations: Counts at return, after repeated result reads, and after
     * runtime close, including empty, group, race, and nested scopes.
     * Expected: Each frozen scope counts once; declared task outcomes and the
     * original mapper failure are retained.
     * Uncertainties: The supplied view omits Combiner's functional signature
     * and specific rejected-argument rules, so those cases are not exercised.
     */
    @Test
    void frozenScopesAreCountedOnceAndOutcomesSurviveClose() {
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        try {
            ParId id = ParId.of("direct");
            ParRuntimeStats retained;

            try (ParRuntime runtime = ParRuntime.builder()
                    .register(id, executor)
                    .defaultPar(id)
                    .recordStats("batch", "empty", "group", "race", "outer", "inner")
                    .build()) {
                Par par = runtime.defaultPar();
                retained = runtime.stats();
                IllegalArgumentException failure = new IllegalArgumentException("mapper");

                TaskBatchResult<Integer> failed = par.batch(BatchOptions.timeout("batch", Duration.ofSeconds(10))
                                .parallelism(1)
                                .joinPolicy(JoinPolicy.AWAIT_ALL))
                        .map(Arrays.asList(1, 2, 3), value -> {
                            if (value == 2) {
                                throw failure;
                            }
                            return value * 10;
                        })
                        .runAll();

                assertEquals(1L, retained.completedScopes());
                assertEquals(1L, retained.failedScopes());
                assertEquals(
                        2L,
                        retained.scope("batch", ParRuntimeStats.Kind.BATCH)
                                .tasks()
                                .successful());
                assertEquals(
                        1L,
                        retained.scope("batch", ParRuntimeStats.Kind.BATCH)
                                .tasks()
                                .failed(FailureCause.Kind.USER_CODE_FAILURE));

                assertEquals(3, failed.results().size());
                assertEquals(3, failed.results().size());
                assertSame(
                        failure,
                        assertThrows(IllegalArgumentException.class, () -> assertNotNull(failed.valuesOrThrow())));
                assertEquals(1L, retained.completedScopes());
                assertEquals(
                        2L,
                        retained.scope("batch", ParRuntimeStats.Kind.BATCH)
                                .tasks()
                                .successful());
                assertEquals(
                        1L,
                        retained.scope("batch", ParRuntimeStats.Kind.BATCH)
                                .tasks()
                                .failed(FailureCause.Kind.USER_CODE_FAILURE));

                TaskBatchResult<Integer> empty = par.batch(BatchOptions.timeout("empty", Duration.ofSeconds(10))
                                .parallelism(1))
                        .map(Collections.<Integer>emptyList(), value -> value)
                        .runAll();
                assertEquals(2L, retained.completedScopes());
                assertEquals(Collections.emptyList(), empty.valuesOrThrow());
                assertEquals(
                        1L,
                        retained.scope("empty", ParRuntimeStats.Kind.BATCH)
                                .confirmed()
                                .successful());
                assertEquals(
                        0L,
                        retained.scope("other", ParRuntimeStats.Kind.BATCH)
                                .confirmed()
                                .successful());
                assertEquals(
                        0L,
                        retained.scope("empty", ParRuntimeStats.Kind.BATCH)
                                .tasks()
                                .successful());
                assertEquals(
                        0L,
                        retained.scope("empty", ParRuntimeStats.Kind.BATCH)
                                .tasks()
                                .failed(FailureCause.Kind.USER_CODE_FAILURE));

                assertNotNull(runtime.group("group", Duration.ofSeconds(10))
                        .par(TaskKey.<Integer>named("task"), par, () -> 7)
                        .runAll());
                assertEquals(3L, retained.completedScopes());
                assertEquals(
                        1L,
                        retained.scope("group", ParRuntimeStats.Kind.GROUP)
                                .tasks()
                                .successful());

                assertNotNull(par.batch(BatchOptions.timeout("race", Duration.ofSeconds(10))
                                .parallelism(1))
                        .map(Collections.singletonList(4), value -> value + 1)
                        .raceK(1));
                assertEquals(4L, retained.completedScopes());
                assertEquals(
                        1L,
                        retained.scope("race", ParRuntimeStats.Kind.RACE)
                                .tasks()
                                .successful());

                TaskBatchResult<Integer> outer = par.batch(BatchOptions.timeout("outer", Duration.ofSeconds(10))
                                .parallelism(1))
                        .map(Collections.singletonList(4), value -> {
                            TaskBatchResult<Integer> inner = par.batch(
                                            BatchOptions.timeout("inner", Duration.ofSeconds(10))
                                                    .parallelism(1))
                                    .map(Collections.singletonList(value), nested -> nested + 1)
                                    .runAll();
                            assertEquals(5L, retained.completedScopes());
                            assertEquals(
                                    1L,
                                    retained.scope("inner", ParRuntimeStats.Kind.BATCH)
                                            .confirmed()
                                            .successful());
                            assertEquals(
                                    0L,
                                    retained.scope("outer", ParRuntimeStats.Kind.BATCH)
                                            .confirmed()
                                            .successful());
                            assertEquals(
                                    0L,
                                    retained.scope("outer", ParRuntimeStats.Kind.BATCH)
                                            .unconfirmed()
                                            .successful());
                            return inner.valuesOrThrow().get(0);
                        })
                        .runAll();
                assertEquals(6L, retained.completedScopes());
                assertEquals(Collections.singletonList(5), outer.valuesOrThrow());
                assertEquals(
                        1L,
                        retained.scope("inner", ParRuntimeStats.Kind.BATCH)
                                .tasks()
                                .successful());
                assertEquals(
                        1L,
                        retained.scope("outer", ParRuntimeStats.Kind.BATCH)
                                .tasks()
                                .successful());
                assertEquals(6L, retained.completedScopes());
            }

            assertEquals(6L, retained.completedScopes());
            assertEquals(1L, retained.failedScopes());
            assertEquals(
                    2L,
                    retained.scope("batch", ParRuntimeStats.Kind.BATCH).tasks().successful());
            assertEquals(
                    1L,
                    retained.scope("batch", ParRuntimeStats.Kind.BATCH)
                            .tasks()
                            .failed(FailureCause.Kind.USER_CODE_FAILURE));
        } finally {
            executor.shutdownNow();
        }
    }
}
