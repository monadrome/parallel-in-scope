package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mockStatic;

import com.google.common.util.concurrent.ForwardingListenableFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.MoreExecutors;
import java.io.IOException;
import java.time.Duration;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

/** Input snapshots keep sequential collections linear and reject null elements before execution. */
class BatchInputSnapshotTest {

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
                BatchCombinedResult<Integer, Integer> execution = par.batch(options)
                        .map(input, value -> value * 2)
                        .combine(par, values -> verifyNotNull(values).size())
                        .runAll();
                assertThat(execution.terminalValueOrThrow()).isEqualTo(3);
                result = execution.batchResult();
            } else {
                result = par.batch(options).map(input, value -> value * 2).runAll();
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
                            par.batch(options)
                                    .map(input, value -> executions.incrementAndGet())
                                    .combine(par, values -> executions.incrementAndGet())
                                    .runAll();
                        } else {
                            par.batch(options)
                                    .map(input, value -> executions.incrementAndGet())
                                    .runAll();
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
    void firstHandoffCannotChangeTheOrderOrIdentityOfRandomAccessInputs() {
        Object first = new Object();
        Object second = new Object();
        Object replacement = new Object();
        List<Object> input = new ArrayList<>(Arrays.asList(first, first, second));
        SettleSignallingExecutor executor = new SettleSignallingExecutor(MoreExecutors.newDirectExecutorService(), 3);
        executor.beforeEachHandoff(() -> Collections.fill(input, replacement));
        ParId id = ParId.of("worker");
        try (ParRuntime runtime = ParRuntime.builder().register(id, executor).build()) {
            List<Object> values = runtime.par(id)
                    .batch("snapshot", Duration.ofSeconds(5))
                    .parallelism(1)
                    .map(input, value -> value)
                    .runAll()
                    .valuesOrThrow();

            assertThat(input).containsExactly(replacement, replacement, replacement);
            assertThat(values).hasSize(3);
            assertThat(values.get(0)).isSameAs(first);
            assertThat(values.get(1)).isSameAs(first);
            assertThat(values.get(2)).isSameAs(second);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void aCheckedFailureEscapingTheCollectionReleasesAdmission() {
        IOException failure = new IOException("snapshot");
        List<Integer> input = new AbstractList<Integer>() {
            @Override
            public Integer get(int index) {
                return sneakyThrow(failure);
            }

            @Override
            public int size() {
                return 1;
            }
        };
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        List<MultiTaskContext> admissions = new ArrayList<>();
        try (ParRuntime runtime = ParRuntime.builder()
                        .register(ParId.of("worker"), executor)
                        .build();
                MockedStatic<MultiTaskContext> ignored = captureAdmissions(admissions)) {
            Par par = runtime.par(ParId.of("worker"));
            BatchOptions options = BatchOptions.timeout("broken-input", Duration.ofSeconds(5));
            assertThatThrownBy(
                            () -> par.batch(options).map(input, value -> value).runAll())
                    .isSameAs(failure);
            assertThat(admissions).hasSize(1);
            assertThat(admissions.get(0).cancellationToken().state()).isEqualTo(CancellationToken.State.CANCELLED);
        } finally {
            executor.shutdownNow();
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> Integer sneakyThrow(Throwable failure) throws T {
        throw (T) failure;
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
            Collection<Integer> shrinking = new ChangingInput(2, List.of(1));

            assertThatThrownBy(() -> par.batch(options)
                            .map(Arrays.asList(1, null), value -> executions.incrementAndGet())
                            .raceK(1))
                    .isInstanceOf(NullPointerException.class);
            assertThatThrownBy(() -> par.batch(options)
                            .map(shrinking, value -> executions.incrementAndGet())
                            .raceK(2))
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

    /** A collection may change between the admission checks and its atomic snapshot. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anEmptySnapshotDoesNotSubscribeOrRunACombine(boolean combined) {
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        List<MultiTaskContext> admissions = new ArrayList<>();
        try (ParRuntime runtime = ParRuntime.builder()
                        .register(ParId.of("worker"), executor)
                        .build();
                MockedStatic<MultiTaskContext> ignored = captureAdmissions(admissions)) {
            Par par = runtime.par(ParId.of("worker"));
            AtomicInteger calls = new AtomicInteger();
            AtomicInteger registrations = new AtomicInteger();
            ForwardingListenableFuture<Void> source =
                    new ForwardingListenableFuture.SimpleForwardingListenableFuture<Void>(
                            Futures.immediateVoidFuture()) {
                        @Override
                        public void addListener(Runnable listener, Executor delivery) {
                            registrations.incrementAndGet();
                            super.addListener(listener, delivery);
                        }
                    };
            BatchOptions options =
                    BatchOptions.timeout("empty", Duration.ofSeconds(5)).cancelOn(source);
            Collection<Integer> input = new ChangingInput(1, List.of());
            if (combined) {
                assertThatThrownBy(() -> par.batch(options)
                                .map(input, value -> calls.incrementAndGet())
                                .combine(par, values -> calls.incrementAndGet())
                                .runAll())
                        .isInstanceOf(IllegalArgumentException.class);
            } else {
                TaskBatchResult<Integer> result = par.batch(options)
                        .map(input, value -> calls.incrementAndGet())
                        .runAll();
                assertThat(result.results()).isEmpty();
                assertThat(result.termination().successful()).isTrue();
            }
            assertThat(registrations).hasValue(0);
            assertThat(calls).hasValue(0);
            assertThat(admissions).hasSize(1);
            assertThat(admissions.get(0).cancellationToken().state()).isEqualTo(CancellationToken.State.CANCELLED);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void raceQuorumUsesTheCopiedPositionsWhenTheCollectionChanges() {
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        try (ParRuntime runtime =
                ParRuntime.builder().register(ParId.of("worker"), executor).build()) {
            Par par = runtime.par(ParId.of("worker"));
            BatchRaceResult<Integer> result = par.batch("grow", Duration.ofSeconds(2))
                    .map(new ChangingInput(1, List.of(3, 4)), i -> i)
                    .raceK(2);
            assertThat(result.winnerValuesOrThrow()).containsExactlyInAnyOrder(3, 4);
            assertThatThrownBy(() -> par.batch("shrink", Duration.ofSeconds(2))
                            .map(new ChangingInput(1, List.of()), i -> i)
                            .raceK(1))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("requires at least one element");
        } finally {
            executor.shutdownNow();
        }
    }

    /** The window must use the copied count even when an earlier size read saw no work. */
    @ParameterizedTest
    @ValueSource(strings = {"map", "combine", "race"})
    void nonemptySnapshotsAlwaysGetAnInitialSlot(String entry) {
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        try (ParRuntime runtime =
                ParRuntime.builder().register(ParId.of("worker"), executor).build()) {
            Par par = runtime.par(ParId.of("worker"));
            BatchOptions options = BatchOptions.timeout("grow", Duration.ofSeconds(2));
            if (entry.equals("map")) {
                assertThat(par.batch(options)
                                .map(new ChangingInput(0, List.of(1)), i -> i)
                                .runAll()
                                .valuesOrThrow())
                        .containsExactly(1);
            } else if (entry.equals("combine")) {
                assertThat(par.batch(options)
                                .map(new ChangingInput(0, List.of(2)), i -> i)
                                .combine(par, values -> verifyNotNull(values).get(0))
                                .runAll()
                                .terminalValueOrThrow())
                        .isEqualTo(2);
            } else {
                assertThat(par.batch(options)
                                .map(new ChangingInput(0, List.of(3), 1), i -> i)
                                .raceK(1)
                                .winnerValuesOrThrow())
                        .containsExactly(3);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    /** Resizing uses the original admission and applies the requested limit to the copy. */
    @ParameterizedTest
    @ValueSource(ints = {1, 5})
    void windowAndTaskMetadataFollowTheSnapshot(int estimate) {
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        List<MultiTaskContext> admissions = new ArrayList<>();
        try (ParRuntime runtime = ParRuntime.builder()
                        .register(ParId.of("worker"), executor)
                        .build();
                MockedStatic<MultiTaskContext> ignored = captureAdmissions(admissions)) {
            Par par = runtime.par(ParId.of("worker"));
            BatchOptions options =
                    BatchOptions.timeout("resize", Duration.ofSeconds(5)).parallelism(2);
            List<MultiTaskContext> tasks = par.batch(options)
                    .map(
                            new ChangingInput(estimate, List.of(1, 2, 3)),
                            value -> verifyNotNull(TaskExecutionContext.current())
                                    .multiTaskContext())
                    .runAll()
                    .valuesOrThrow();
            assertThat(admissions).hasSize(1);
            MultiTaskContext admission = admissions.get(0);
            assertThat(tasks).hasSize(3).allSatisfy(task -> {
                assertThat(task.taskCount()).isEqualTo(3);
                assertThat(task.effectiveParallelism()).isEqualTo(2);
                assertThat(task.unitId()).isEqualTo(admission.unitId());
                assertThat(task.cancellationToken()).isSameAs(admission.cancellationToken());
                assertThat(task.deadlineNanos()).isEqualTo(admission.deadlineNanos());
                assertThat(task.executor()).isSameAs(admission.executor());
            });
        } finally {
            executor.shutdownNow();
        }
    }

    /** Force a size change before copying without depending on thread scheduling. */
    private static final class ChangingInput extends java.util.AbstractCollection<Integer> {
        private final int estimate;
        private final List<Integer> snapshot;
        private final int[] earlier;
        private int reads;

        private ChangingInput(int estimate, List<Integer> snapshot, int... earlier) {
            this.estimate = estimate;
            this.snapshot = snapshot;
            this.earlier = earlier;
        }

        @Override
        public boolean isEmpty() {
            return false;
        }

        @Override
        public int size() {
            return reads < earlier.length ? earlier[reads++] : estimate;
        }

        @Override
        public java.util.Iterator<Integer> iterator() {
            return snapshot.iterator();
        }

        @Override
        public Object[] toArray() {
            return snapshot.toArray();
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
