package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mockStatic;

import com.google.common.util.concurrent.MoreExecutors;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

/** Input snapshots keep sequential collections linear and reject null elements before execution. */
class BatchInputSnapshotTest {

    @Test
    void firstHandoffCannotChangeTheOrderOrIdentityOfRandomAccessInputs() {
        Object first = new Object();
        Object second = new Object();
        Object replacement = new Object();
        List<Object> input = new ArrayList<>(Arrays.asList(first, second, first));
        SettleSignallingExecutor executor = new SettleSignallingExecutor(MoreExecutors.newDirectExecutorService(), 3);
        executor.beforeEachHandoff(() -> Collections.fill(input, replacement));
        ParId id = ParId.of("worker");
        try (ParRuntime runtime = ParRuntime.builder().register(id, executor).build()) {
            List<Object> values = runtime.par(id)
                    .map(
                            input,
                            value -> value,
                            BatchOptions.timeout("snapshot", Duration.ofSeconds(5))
                                    .parallelism(1))
                    .valuesOrThrow();

            assertThat(input).containsExactly(replacement, replacement, replacement);
            assertThat(values).hasSize(3);
            assertThat(values.get(0)).isSameAs(first);
            assertThat(values.get(1)).isSameAs(second);
            assertThat(values.get(2)).isSameAs(first);
        } finally {
            executor.shutdownNow();
        }
    }

    /** Both batch entry points traverse sequential inputs without indexed reads. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sequentialInputsAreSnapshottedBeforePreparingTasks(boolean combined) {
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        try (ParRuntime runtime =
                ParRuntime.builder().register(ParId.of("worker"), executor).build()) {
            SequentialInput input = new SequentialInput();
            input.addAll(Arrays.asList(1, 2, 3));
            Par par = runtime.par(ParId.of("worker"));
            BatchOptions options = BatchOptions.timeout("snapshot", Duration.ofSeconds(5));
            TaskBatchResult<Integer> result;
            if (combined) {
                BatchCombinedResult<Integer, Integer> execution = par.mapAndCombine(
                        input,
                        value -> value * 2,
                        options,
                        par,
                        values -> verifyNotNull(values).size());
                assertThat(execution.terminalValueOrThrow()).isEqualTo(3);
                result = execution.batchResult();
            } else {
                result = par.map(input, value -> value * 2, options);
            }
            assertThat(result.valuesOrThrow()).containsExactly(2, 4, 6);
            assertThat(input.indexedReads).isZero();
        } finally {
            executor.shutdownNow();
        }
    }

    /** Null input elements cannot execute any mapper or terminal execution in either entry point. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @SuppressWarnings("NullAway")
    void nullElementsAreRejectedBeforeAnyTaskRuns(boolean combined) {
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        List<MultiTaskContext> admissions = new ArrayList<>();
        try (ParRuntime runtime = ParRuntime.builder()
                        .register(ParId.of("worker"), executor)
                        .build();
                MockedStatic<MultiTaskContext> ignored = captureAdmissions(admissions)) {
            Par par = runtime.par(ParId.of("worker"));
            List<Integer> input = Arrays.asList(1, null, 3);
            AtomicInteger executions = new AtomicInteger();
            BatchOptions options = BatchOptions.timeout("null-input", Duration.ofSeconds(5));
            assertThatThrownBy(() -> {
                        if (combined) {
                            par.mapAndCombine(
                                    input,
                                    value -> executions.incrementAndGet(),
                                    options,
                                    par,
                                    values -> executions.incrementAndGet());
                        } else {
                            par.map(input, value -> executions.incrementAndGet(), options);
                        }
                    })
                    .isInstanceOf(NullPointerException.class);
            assertThat(executions).hasValue(0);
            assertThat(admissions).hasSize(1);
            assertThat(admissions.get(0).cancellationToken().state()).isEqualTo(CancellationToken.State.CANCELLED);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @SuppressWarnings("NullAway")
    void aRaceRejectsNullElementsAndAShrunkSnapshotBeforeAnyTaskRuns() {
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        List<MultiTaskContext> admissions = new ArrayList<>();
        try (ParRuntime runtime = ParRuntime.builder()
                        .register(ParId.of("worker"), executor)
                        .build();
                MockedStatic<MultiTaskContext> ignored = captureAdmissions(admissions)) {
            Par par = runtime.par(ParId.of("worker"));
            AtomicInteger executions = new AtomicInteger();
            BatchOptions options = BatchOptions.timeout("race-input", Duration.ofSeconds(5));
            Collection<Integer> shrinking = new java.util.AbstractCollection<Integer>() {
                @Override
                public int size() {
                    return 2;
                }

                @Override
                public java.util.Iterator<Integer> iterator() {
                    return Collections.singletonList(1).iterator();
                }

                @Override
                public Object[] toArray() {
                    return new Object[] {1};
                }
            };

            assertThatThrownBy(
                            () -> par.raceK(1, Arrays.asList(1, null), value -> executions.incrementAndGet(), options))
                    .isInstanceOf(NullPointerException.class);
            assertThatThrownBy(() -> par.raceK(2, shrinking, value -> executions.incrementAndGet(), options))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("k must be between 1 and 1");

            assertThat(executions).hasValue(0);
            assertThat(admissions).hasSize(2);
            for (MultiTaskContext unit : admissions) {
                assertThat(unit.cancellationToken().state()).isEqualTo(CancellationToken.State.CANCELLED);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    /** Capture real units on the calling thread before input snapshotting can fail. */
    private static MockedStatic<MultiTaskContext> captureAdmissions(List<MultiTaskContext> admissions) {
        return mockStatic(MultiTaskContext.class, invocation -> {
            Object value = invocation.callRealMethod();
            if (value instanceof MultiTaskContext) {
                admissions.add((MultiTaskContext) value);
            }
            return value;
        });
    }

    /** Linked input that records indexed traversal without changing its collection behavior. */
    private static final class SequentialInput extends LinkedList<Integer> {
        private static final long serialVersionUID = 1L;
        private int indexedReads;

        /** Records accesses that would require a linked-list walk for every prepared element. */
        @Override
        public Integer get(int index) {
            indexedReads++;
            return super.get(index);
        }
    }
}
