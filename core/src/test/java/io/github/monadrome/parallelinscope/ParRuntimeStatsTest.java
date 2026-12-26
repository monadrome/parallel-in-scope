package io.github.monadrome.parallelinscope;

import static io.github.monadrome.parallelinscope.ParRuntimeStats.Kind.BATCH;
import static io.github.monadrome.parallelinscope.ParRuntimeStats.Kind.COMBINED_BATCH;
import static io.github.monadrome.parallelinscope.ParRuntimeStats.Kind.GROUP;
import static io.github.monadrome.parallelinscope.ParRuntimeStats.Kind.RACE;
import static io.github.monadrome.parallelinscope.ParRuntimeStats.SizeBucket.EMPTY;
import static io.github.monadrome.parallelinscope.ParRuntimeStats.SizeBucket.FIVE_TO_SIXTEEN;
import static io.github.monadrome.parallelinscope.ParRuntimeStats.SizeBucket.ONE;
import static io.github.monadrome.parallelinscope.ParRuntimeStats.SizeBucket.OVER_SIXTY_FOUR;
import static io.github.monadrome.parallelinscope.ParRuntimeStats.SizeBucket.SEVENTEEN_TO_SIXTY_FOUR;
import static io.github.monadrome.parallelinscope.ParRuntimeStats.SizeBucket.TWO_TO_FOUR;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.AbstractFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.Uninterruptibles;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(20)
class ParRuntimeStatsTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final ParId IO = ParId.of("io");
    private static final BatchOptions OPTIONS =
            BatchOptions.timeout("read", TIMEOUT).parallelism(1);
    private final ExecutorService direct = MoreExecutors.newDirectExecutorService();

    @AfterEach
    void stop() {
        direct.shutdownNow();
    }

    @Test
    @SuppressWarnings("NullAway") // Exercise the public null guard.
    void optInValidatesNamesAndFreezesConfigurationPerRuntime() {
        ParRuntime.Builder builder = ParRuntime.builder().register(IO, direct);
        try (ParRuntime disabled = builder.build()) {
            assertThatThrownBy(disabled::stats).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> builder.recordStats("a", "a")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> builder.recordStats(" ")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> builder.recordStats("other")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> builder.recordStats("a", null)).isInstanceOf(NullPointerException.class);
            String[] names = {"read", "Read"};
            builder.recordStats(names);
            names[0] = "wrong";
            assertThatThrownBy(builder::recordStats).isInstanceOf(IllegalStateException.class);
            try (ParRuntime first = builder.build();
                    ParRuntime second = builder.build()) {
                assertThat(first.stats().operations()).containsExactlyInAnyOrder("read", "Read", "other");
                assertThat(first.par(IO)
                                .batch(OPTIONS)
                                .map(Arrays.asList(1, 2), i -> i)
                                .runAll()
                                .valuesOrThrow())
                        .containsExactly(1, 2);
                assertThat(first.stats().scope("read", BATCH).tasks().successful())
                        .isEqualTo(2);
                assertThat(first.stats().scope("Read", BATCH).tasks().successful())
                        .isZero();
                assertThat(second.stats().completedScopes()).isZero();
            }
            assertThatThrownBy(disabled::stats).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void concurrentCallsShareOnlyTheConfiguredBucketsAndResultsStayReadableAfterClose() {
        ParRuntimeStats stats;
        try (ParRuntime runtime =
                ParRuntime.builder().register(IO, direct).recordStats("read").build()) {
            stats = runtime.stats();
            Par par = runtime.par(IO);
            IntStream.range(0, 100).parallel().forEach(i -> {
                assertThat(par.batch(OPTIONS)
                                .map(Arrays.asList(1, 2, 3), x -> x)
                                .runAll()
                                .results())
                        .hasSize(3);
                assertThat(par.batch("request-" + i, TIMEOUT)
                                .map(Collections.emptyList(), x -> x)
                                .runAll()
                                .results())
                        .isEmpty();
            });
            assertThatThrownBy(() ->
                            par.batch(OPTIONS).map(Arrays.asList(1), x -> x).raceK(0))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(stats.operations()).containsExactlyInAnyOrder("other", "read");
        assertThat(stats.completedScopes()).isEqualTo(200);
        assertThat(stats.scope("read", BATCH).tasks().successful()).isEqualTo(300);
        assertThat(stats.scope("other", BATCH).confirmed().successful()).isEqualTo(100);
        assertThat(stats.scope("unknown", BATCH)).isSameAs(stats.scope("other", BATCH));
        assertThat(stats.failedScopes()).isZero();
        assertThat(stats.unconfirmedExits()).isZero();
    }

    @Test
    void nestedScopesAndRepeatedReadsCountEachReturnedResultOnce() {
        try (ParRuntime runtime =
                ParRuntime.builder().register(IO, direct).recordStats().build()) {
            Par par = runtime.par(IO);
            TaskBatchResult<Integer> batch = par.batch(OPTIONS.joinPolicy(JoinPolicy.AWAIT_ALL))
                    .map(Arrays.asList(1, 2), i -> {
                        if (i == 1) {
                            throw new IllegalArgumentException();
                        }
                        return i;
                    })
                    .runAll();
            assertThatThrownBy(batch::valuesOrThrow).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(batch::valuesOrThrow).isInstanceOf(IllegalArgumentException.class);
            TaskGroupResult<Void> group = runtime.group("lookup", TIMEOUT)
                    .par(
                            TaskKey.named("inner"),
                            par,
                            () -> runtime.group("empty", TIMEOUT).runAll())
                    .runAll();
            assertThat(group.termination().successful()).isTrue();
            ParRuntimeStats stats = runtime.stats();
            assertThat(stats.operations()).containsExactly("other");
            assertThat(stats.scope("lookup", GROUP).confirmed().successful()).isEqualTo(2);
            assertThat(stats.scope("lookup", GROUP).tasks().successful()).isEqualTo(1);
            assertThat(stats.scope("read", BATCH).tasks().successful()).isEqualTo(1);
            assertThat(stats.scope("read", BATCH).tasks().failed(FailureCause.Kind.USER_CODE_FAILURE))
                    .isEqualTo(1);
            assertThat(stats.completedScopes()).isEqualTo(3);
            assertThat(stats.failedScopes()).isEqualTo(1);
        }
    }

    @Test
    void combinedBatchAndFailedGroupDistinguishElementsAndSkippedCombine() {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        ParId combine = ParId.of("combine");
        try (ParRuntime runtime = ParRuntime.builder()
                .register(IO, direct)
                .register(combine, worker)
                .recordTimings()
                .build()) {
            Par par = runtime.par(IO);
            BatchCombinedResult<Integer, Integer> reduced = par.batch(OPTIONS)
                    .map(Arrays.asList(1, 2), i -> i)
                    .<Integer>combine(runtime.par(combine), values -> {
                        throw new IllegalStateException();
                    })
                    .runAll();
            assertThat(reduced.termination().successful()).isFalse();
            TaskGroupResult<Integer> failed = runtime.group("lookup", TIMEOUT)
                    .par(TaskKey.named("bad"), par, () -> {
                        throw new IllegalArgumentException();
                    })
                    .combineValues(TaskKey.named("skip"), runtime.par(combine), values -> 1)
                    .runAll();
            assertThat(failed.termination().successful()).isFalse();
            ParRuntimeStats stats = runtime.stats();
            assertThat(stats.completedScopes()).isEqualTo(2);
            assertThat(stats.failedScopes()).isEqualTo(2);
            assertThat(stats.successfulScopes()).isZero();
            assertThat(stats.cancelledScopes()).isZero();
            assertThat(stats.failedTasks()).isEqualTo(2);
            assertThat(stats.successfulTasks()).isEqualTo(2);
            assertThat(stats.totalTasks()).isEqualTo(5);
            assertThat(stats.cancelledTasks()).isEqualTo(1);
            ParRuntimeStats.Counts group = stats.scope("lookup", GROUP);
            assertThat(group.size(TWO_TO_FOUR)).isOne();
            assertThat(group.tasks().failed()).isOne();
            assertThat(group.timings().tasks().executionDuration().count()).isOne();
            assertThat(group.timings().combine().untimed()).isOne();
            assertThat(group.timings().combine().neverStarted()).isOne();
            assertThat(group.timings().combine().missingObservations()).isZero();
            assertThat(group.timings().combine().preSubmissionDuration().count())
                    .isZero();
            assertThat(group.timings().combine().dispatchDuration().count()).isZero();
            assertThat(group.timings().combine().executionDuration().count()).isZero();
            assertThat(group.timings().combine().waitDuration().count()).isZero();
            assertDurations(group.timings(), 1);
            ParRuntimeStats.Counts batch = stats.scope("read", COMBINED_BATCH);
            assertThat(batch.tasks().successful()).isEqualTo(2);
            assertThat(batch.size(TWO_TO_FOUR)).isOne();
            assertDurations(batch.timings(), 1);
            assertThat(batch.timings().tasks().executionDuration().count()).isEqualTo(2);
            assertTaskDurations(batch.timings().combine(), requireNonNull(reduced.terminal()));
            assertThat(batch.combine().failed(FailureCause.Kind.USER_CODE_FAILURE))
                    .isEqualTo(1);
            assertThat(stats.scope("lookup", GROUP).combine().cancelled(CancellationReason.Kind.ABORTED_BY_FAIL_FAST))
                    .isEqualTo(1);
        } finally {
            worker.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 20})
    void winningRaceFreezesTwoOutstandingExecutionsEvenAfterCleanup(long graceMillis) throws Exception {
        Duration grace = Duration.ofMillis(graceMillis);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        try (ParRuntime runtime = ParRuntime.builder()
                .register(IO, pool)
                .recordStats("read")
                .recordTimings()
                .build()) {
            BatchRaceResult<Integer> result = runtime.par(IO)
                    .batch("read", TIMEOUT)
                    .closeGrace(grace)
                    .map(Arrays.asList(1, 2, 3), i -> {
                        if (i == 3) {
                            assertThat(Uninterruptibles.awaitUninterruptibly(entered, 3, TimeUnit.SECONDS))
                                    .isTrue();
                        } else {
                            entered.countDown();
                            assertThat(Uninterruptibles.awaitUninterruptibly(release, 10, TimeUnit.SECONDS))
                                    .isTrue();
                        }
                        return i;
                    })
                    .raceK(1);
            assertThat(result.winnerValuesOrThrow()).containsExactly(3);
            assertThat(runtime.snapshot().unexitedExecutionSignals()).isEqualTo(1);
            release.countDown();
            runtime.close();
            assertThat(runtime.awaitQuiescence(TIMEOUT)).isTrue();
            assertThat(runtime.snapshot().unexitedExecutionSignals()).isZero();
            ParRuntimeStats stats = runtime.stats();
            ParRuntimeStats.Counts race = stats.scope("read", RACE);
            assertThat(stats.unconfirmedScopes()).isOne();
            assertThat(stats.successfulScopes()).isOne();
            assertThat(race.size(TWO_TO_FOUR)).isOne();
            assertThat(race.tasks().total()).isEqualTo(3);
            assertThat(race.tasks().cancelled()).isEqualTo(2);
            assertThat(race.timings().tasks().untimed()).isEqualTo(2);
            assertThat(race.timings().tasks().missingObservations()).isEqualTo(2);
            assertThat(race.timings().tasks().neverStarted()).isZero();
            assertSplit(
                    race.timings().tasks(), requireNonNull(result.completions().get(2)));
            assertThat(race.timings().tasks().waitDuration().count()).isOne();
            assertThat(race.timings().tasks().executionDuration().count()).isOne();
            assertDurations(race.timings(), 1);
            assertThat(race.timings().cleanupDuration().totalNanos()).isGreaterThanOrEqualTo((double) grace.toNanos());
            assertThat(race.unconfirmed().successful()).isEqualTo(1);
            assertThat(race.unconfirmedExits()).isEqualTo(2);
            assertThat(race.tasks().successful()).isEqualTo(1);
            assertThat(race.tasks().cancelled(CancellationReason.Kind.QUORUM_REACHED))
                    .isEqualTo(2);
            assertThat(stats.completedScopes()).isEqualTo(1);
            assertThat(stats.unconfirmedExits()).isEqualTo(2);
            assertThat(stats.cancelledTasks()).isEqualTo(2);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void sizesCountEveryLogicalPositionOnceEvenWithoutTimings() {
        try (ParRuntime runtime =
                ParRuntime.builder().register(IO, direct).recordStats().build()) {
            ParRuntimeStats stats = runtime.stats();
            assertThat(stats.timingsEnabled()).isFalse();
            assertThat(runtime.startTiming()).isNull();
            ParRuntimeStats.Counts counts = stats.scope("other", BATCH);
            assertThatThrownBy(counts::timings).isInstanceOf(IllegalStateException.class);
            for (int size : new int[] {0, 1, 2, 4, 5, 16, 17, 64, 65}) {
                TaskBatchResult<?> unused = runtime.par(IO)
                        .batch(OPTIONS)
                        .map(Collections.nCopies(size, 1), i -> i)
                        .runAll();
            }
            assertThat(ParRuntimeStats.SizeBucket.values())
                    .extracting(ParRuntimeStats.SizeBucket::range)
                    .containsExactly("0", "1", "2-4", "5-16", "17-64", "65+");
            assertThat(counts.size(EMPTY)).isOne();
            assertThat(counts.size(ONE)).isOne();
            assertThat(counts.size(TWO_TO_FOUR)).isEqualTo(2);
            assertThat(counts.size(FIVE_TO_SIXTEEN)).isEqualTo(2);
            assertThat(counts.size(SEVENTEEN_TO_SIXTY_FOUR)).isEqualTo(2);
            assertThat(counts.size(OVER_SIXTY_FOUR)).isOne();
            assertThat(stats.successfulScopes()).isEqualTo(9);
            assertThat(stats.successfulTasks()).isEqualTo(174);
        }
    }

    @Test
    void timingsCanEnableStatisticsAloneOrWithNamedOperations() {
        ParRuntime.Builder builder = ParRuntime.builder().register(IO, direct).recordTimings();
        assertThatThrownBy(builder::recordTimings).isInstanceOf(IllegalStateException.class);
        try (ParRuntime first = builder.build();
                ParRuntime second = builder.recordStats("read").build()) {
            assertThat(first.stats().operations()).containsExactly("other");
            assertThat(first.stats().timingsEnabled()).isTrue();
            assertThat(second.stats().operations()).containsExactlyInAnyOrder("read", "other");
            Par par = second.par(IO);
            TaskBatchResult<?> unusedEmpty =
                    par.batch(OPTIONS).map(Collections.emptyList(), i -> i).runAll();
            TaskBatchResult<?> unused =
                    par.batch(OPTIONS).map(Arrays.asList(1, 2), i -> i).runAll();
            assertThatThrownBy(() ->
                            par.batch(OPTIONS).map(Arrays.asList(1), i -> i).raceK(0))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(second.stats().completedScopes()).isEqualTo(2);
            ParRuntimeStats.Timings samples =
                    second.stats().scope("read", BATCH).timings();
            assertDurations(samples, 2);
            assertThat(samples.tasks().untimed()).isZero();
            assertThat(samples.tasks().waitDuration().count()).isEqualTo(2);
            assertThat(samples.tasks().executionDuration().count()).isEqualTo(2);
            assertThat(samples.tasks().preSubmissionDuration().count()).isEqualTo(2);
            assertThat(samples.tasks().dispatchDuration().count()).isEqualTo(2);
            assertThat(first.stats().completedScopes()).isZero();
            assertThat(second.stats()
                            .scope("other", BATCH)
                            .timings()
                            .scopeDuration()
                            .count())
                    .isZero();
        }
    }

    @Test
    void inlineWindowRefillRecordsHandoffBetweenPreviousExitAndExecutorEntry() {
        SettleSignallingExecutor executor = new SettleSignallingExecutor(direct, 2);
        List<Long> arrivals = new ArrayList<>();
        executor.beforeEachHandoff(() -> arrivals.add(System.nanoTime()));
        try (ParRuntime runtime =
                ParRuntime.builder().register(IO, executor).recordTimings().build()) {
            TaskBatchResult<Integer> result = runtime.par(IO)
                    .batch(OPTIONS)
                    .map(Arrays.asList(1, 2), i -> i)
                    .runAll();
            assertThat(result.valuesOrThrow()).containsExactly(1, 2);
            assertThat(arrivals).hasSize(2);
            TaskExitObservation<Integer> first =
                    requireNonNull(result.completions().get(0));
            TaskExitObservation<Integer> second =
                    requireNonNull(result.completions().get(1));
            assertThat(first.handoffTimeNanos()).isBetween(first.submitTimeNanos(), arrivals.get(0));
            assertThat(second.handoffTimeNanos()).isBetween(first.endTimeNanos(), arrivals.get(1));
            assertThat(arrivals.get(0)).isLessThanOrEqualTo(first.startTimeNanos());
            assertThat(arrivals.get(1)).isLessThanOrEqualTo(second.startTimeNanos());
            assertSplit(runtime.stats().scope("read", BATCH).timings().tasks(), first, second);
        }
    }

    @Test
    void adoptedSourcesKeepTheirTimingsWithoutExecutorSamples() {
        try (ParRuntime runtime =
                ParRuntime.builder().register(IO, direct).recordTimings().build()) {
            TaskGroupResult<Void> result = runtime.group("mixed", TIMEOUT)
                    .adopt(TaskKey.named("adopted"), Futures.immediateFuture(1))
                    .par(TaskKey.named("local"), runtime.par(IO), () -> 2)
                    .runAll();
            TaskExitObservation<?> adopted = requireNonNull(result.members().get("adopted"));
            TaskExitObservation<?> local = requireNonNull(result.members().get("local"));
            assertThat(adopted.handoffTimeNanos()).isNull();
            ParRuntimeStats.TaskTimings samples =
                    runtime.stats().scope("mixed", GROUP).timings().tasks();
            assertThat(samples.waitDuration().count()).isEqualTo(2);
            assertThat(samples.executionDuration().count()).isEqualTo(2);
            assertThat(samples.untimed()).isZero();
            assertThat(samples.waitDuration().totalNanos()).isEqualTo((double)
                    (local.waitTime().toNanos() + adopted.waitTime().toNanos()));
            assertSplit(samples, local);
        }
    }

    @Test
    void cancellationInsideExecuteOmitsTheHandoffFromTheSkippedSnapshot() throws Exception {
        try (ParRuntime runtime =
                ParRuntime.builder().register(IO, direct).recordTimings().build()) {
            TaskExecutionContext context = PreparedStates.trackedTaskContext(runtime.par(IO), OPTIONS);
            ExecutionPhaseHintFuture<Integer> task = TaskSubmissions.prepare(context, () -> 1);

            task.submitPrepared(command -> task.cancel(false));

            assertThat(task.isCancelled()).isTrue();
            assertThat(context.handoffTimeNanos()).isNotNull();
            TaskExitObservation<Integer> skipped =
                    requireNonNull(task.observation()).view().get(2, TimeUnit.SECONDS);
            assertThat(skipped.neverStarted()).isTrue();
            assertThat(skipped.handoffTimeNanos()).isNull();
        }
    }

    @Test
    void rejectedAndAbandonedPositionsAreKnownNeverStarted() {
        ExecutorService stopped = Executors.newSingleThreadExecutor();
        stopped.shutdown();
        try (ParRuntime runtime =
                ParRuntime.builder().register(IO, stopped).recordTimings().build()) {
            TaskBatchResult<Integer> result = runtime.par(IO)
                    .batch(OPTIONS)
                    .map(Arrays.asList(1, 2), i -> i)
                    .runAll();
            assertThat(result.termination().successful()).isFalse();
            ParRuntimeStats.TaskTimings samples =
                    runtime.stats().scope("read", BATCH).timings().tasks();
            assertThat(samples.neverStarted()).isEqualTo(2);
            assertThat(samples.missingObservations()).isZero();
            assertThat(samples.untimed()).isEqualTo(2);
            assertThat(samples.preSubmissionDuration().count()).isZero();
            assertThat(samples.dispatchDuration().count()).isZero();
        }
    }

    @Test
    void countsOnlyAndDisabledRuntimesOmitTheHandoffReading() {
        ParRuntime.Builder builder = ParRuntime.builder().register(IO, direct);
        try (ParRuntime disabled = builder.build();
                ParRuntime counts = builder.recordStats().build()) {
            for (ParRuntime runtime : Arrays.asList(disabled, counts)) {
                TaskBatchResult<Integer> result = runtime.par(IO)
                        .batch(OPTIONS)
                        .map(Collections.singletonList(1), i -> i)
                        .runAll();
                assertThat(requireNonNull(result.completions().get(0)).handoffTimeNanos())
                        .isNull();
            }
        }
    }

    @Test
    void equalStartAndEndReadingsAreARealSample() {
        TaskExitObservation<Integer> observation = TaskExitObservation.snapshot(
                "read", null, 0, 100L, 123L, 123L, 123L, TaskTermination.success(1), 1, null);
        TaskBatchResult<Integer> frozen = new TaskBatchResult<>(
                "read",
                Collections.singletonList(ImmediateResult.succeeded(1)),
                Collections.singletonList(observation),
                Collections.emptyMap());
        try (ParRuntime runtime =
                ParRuntime.builder().register(IO, direct).recordTimings().build()) {
            ParRuntimeStats.Counts counts = runtime.stats().scope("read", BATCH);
            ScopeTiming timing = requireNonNull(runtime.startTiming());
            timing.cleanupFinished(System.nanoTime() - 23);
            counts.record(ScopeTiming.frozen(timing, frozen), timing);
            assertThat(counts.timings().cleanupDuration().totalNanos())
                    .isEqualTo((double) timing.cleanupNanos())
                    .isGreaterThanOrEqualTo(23.0);
            assertThat(counts.timings().scopeDuration().totalNanos()).isEqualTo((double) timing.elapsedNanos());
            assertTaskDurations(counts.timings().tasks(), observation);
            assertThat(counts.timings().tasks().waitDuration().totalNanos()).isEqualTo(23.0);
            assertThat(counts.timings().tasks().preSubmissionDuration().totalNanos())
                    .isEqualTo(23.0);
            assertThat(counts.timings().tasks().dispatchDuration().totalNanos()).isZero();
            assertThat(counts.timings().tasks().executionDuration().totalNanos())
                    .isZero();
        }
    }

    @Test
    void timingsMatchFrozenObservationsIncludingSuccessfulCombines() {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        ParId combine = ParId.of("combine");
        try (ParRuntime runtime = ParRuntime.builder()
                .register(IO, direct)
                .register(combine, worker)
                .recordStats("read")
                .recordTimings()
                .build()) {
            Par par = runtime.par(IO);
            Par reducer = runtime.par(combine);
            BatchCombinedResult<Integer, Integer> reduced = par.batch(OPTIONS)
                    .map(Arrays.asList(1, 2, 3, 4), i -> i)
                    .combine(reducer, List::size)
                    .runAll();
            TaskGroupResult<Integer> group = runtime.group("lookup", TIMEOUT)
                    .par(TaskKey.named("first"), par, () -> 1)
                    .combineValues(TaskKey.named("count"), reducer, values -> 1)
                    .runAll();
            ParRuntimeStats stats = runtime.stats();
            assertThat(stats.successfulScopes()).isEqualTo(2);
            assertThat(stats.successfulTasks()).isEqualTo(7);
            assertThat(stats.totalTasks()).isEqualTo(7);
            assertThat(stats.unconfirmedScopes()).isZero();
            ParRuntimeStats.Counts batch = stats.scope("read", COMBINED_BATCH);
            assertThat(batch.size(FIVE_TO_SIXTEEN)).isOne();
            assertThat(batch.timings().tasks().executionDuration().count()).isEqualTo(4);
            assertThat(batch.timings().tasks().waitDuration().totalNanos())
                    .isEqualTo((double) reduced.batchResult().completions().stream()
                            .mapToLong(o -> requireNonNull(o).waitTime().toNanos())
                            .sum());
            assertThat(batch.timings().tasks().executionDuration().totalNanos())
                    .isEqualTo((double) reduced.batchResult().completions().stream()
                            .mapToLong(o -> requireNonNull(o).executionTime().toNanos())
                            .sum());
            assertSplit(
                    batch.timings().tasks(),
                    reduced.batchResult().completions().toArray(new TaskExitObservation<?>[0]));
            assertTaskDurations(batch.timings().combine(), requireNonNull(reduced.terminal()));
            ParRuntimeStats.Counts grouped = stats.scope("other", GROUP);
            assertThat(grouped.size(TWO_TO_FOUR)).isOne();
            assertTaskDurations(
                    grouped.timings().tasks(), requireNonNull(group.members().get("first")));
            assertTaskDurations(grouped.timings().combine(), requireNonNull(group.terminal()));
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void missingGroupObservationStaysUntimedAfterLateSettlement() {
        StubbornFuture future = new StubbornFuture();
        try (ParRuntime runtime =
                ParRuntime.builder().register(IO, direct).recordTimings().build()) {
            TaskGroupResult<Void> result = runtime.group("late", Duration.ofMillis(100))
                    .closeGrace(Duration.ZERO)
                    .adopt(TaskKey.named("pending"), future)
                    .runAll();
            future.complete();
            assertThat(result.members()).isEmpty();
            ParRuntimeStats stats = runtime.stats();
            assertThat(stats.cancelledScopes()).isOne();
            assertThat(stats.unconfirmedScopes()).isOne();
            assertThat(stats.totalTasks()).isOne();
            ParRuntimeStats.Counts group = stats.scope("other", GROUP);
            assertThat(group.size(ONE)).isOne();
            assertThat(group.timings().tasks().untimed()).isOne();
            assertThat(group.timings().tasks().missingObservations()).isOne();
            assertThat(group.timings().tasks().neverStarted()).isZero();
            assertThat(group.timings().tasks().dispatchDuration().count()).isZero();
            assertThat(group.timings().tasks().executionDuration().count()).isZero();
            assertThat(group.timings().combine().untimed()).isZero();
        } finally {
            future.complete();
        }
    }

    @Test
    void groupCleanupIncludesTheBudgetSpentWaitingForALateSource() {
        Duration grace = Duration.ofMillis(20);
        StubbornFuture future = new StubbornFuture();
        try (ParRuntime runtime =
                ParRuntime.builder().register(IO, direct).recordTimings().build()) {
            TaskGroupResult<Void> result = runtime.group("late", Duration.ofMillis(100))
                    .closeGrace(grace)
                    .adopt(TaskKey.named("pending"), future)
                    .runAll();
            assertThat(result.unexitedExecutions()).containsEntry("pending", 1);
            ParRuntimeStats.Timings samples =
                    runtime.stats().scope("other", GROUP).timings();
            assertDurations(samples, 1);
            assertThat(samples.cleanupDuration().totalNanos()).isGreaterThanOrEqualTo((double) grace.toNanos());
        } finally {
            future.complete();
        }
    }

    private static final class StubbornFuture extends AbstractFuture<Integer> {
        @Override
        public boolean cancel(boolean interrupt) {
            return false;
        }

        void complete() {
            set(1);
        }
    }

    private static void assertDurations(ParRuntimeStats.Timings samples, int count) {
        assertThat(samples.scopeDuration().count()).isEqualTo(count);
        assertThat(samples.cleanupDuration().count()).isEqualTo(count);
        assertThat(samples.cleanupDuration().totalNanos()).isNotNegative();
        assertThat(samples.scopeDuration().totalNanos())
                .isGreaterThanOrEqualTo(samples.cleanupDuration().totalNanos());
    }

    private static void assertSplit(ParRuntimeStats.TaskTimings samples, TaskExitObservation<?>... tasks) {
        long before = 0;
        long after = 0;
        for (TaskExitObservation<?> task : tasks) {
            long handoff = requireNonNull(task.handoffTimeNanos());
            before += handoff - task.submitTimeNanos();
            after += task.startTimeNanos() - handoff;
            assertThat(handoff - task.submitTimeNanos()).isNotNegative();
            assertThat(task.startTimeNanos() - handoff).isNotNegative();
        }
        assertThat(samples.preSubmissionDuration().count()).isEqualTo(tasks.length);
        assertThat(samples.dispatchDuration().count()).isEqualTo(tasks.length);
        assertThat(samples.preSubmissionDuration().totalNanos()).isEqualTo((double) before);
        assertThat(samples.dispatchDuration().totalNanos()).isEqualTo((double) after);
    }

    private static void assertTaskDurations(ParRuntimeStats.TaskTimings samples, TaskExitObservation<?> task) {
        assertSplit(samples, task);
        assertThat(samples.untimed()).isZero();
        assertThat(samples.waitDuration().count()).isOne();
        assertThat(samples.executionDuration().count()).isOne();
        assertThat(samples.waitDuration().totalNanos())
                .isEqualTo((double) task.waitTime().toNanos());
        assertThat(samples.executionDuration().totalNanos())
                .isEqualTo((double) task.executionTime().toNanos());
    }
}
