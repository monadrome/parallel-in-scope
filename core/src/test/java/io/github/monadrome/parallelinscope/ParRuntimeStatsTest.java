package io.github.monadrome.parallelinscope;

import static io.github.monadrome.parallelinscope.ParRuntimeStats.Kind.BATCH;
import static io.github.monadrome.parallelinscope.ParRuntimeStats.Kind.COMBINED_BATCH;
import static io.github.monadrome.parallelinscope.ParRuntimeStats.Kind.GROUP;
import static io.github.monadrome.parallelinscope.ParRuntimeStats.Kind.RACE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.Uninterruptibles;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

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
                                .map(Arrays.asList(1, 2), i -> i, OPTIONS)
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
                assertThat(par.map(Arrays.asList(1, 2, 3), x -> x, OPTIONS).results())
                        .hasSize(3);
                assertThat(par.map(Collections.emptyList(), x -> x, BatchOptions.timeout("request-" + i, TIMEOUT))
                                .results())
                        .isEmpty();
            });
            assertThatThrownBy(() -> par.raceK(0, Arrays.asList(1), x -> x, OPTIONS))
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
            TaskBatchResult<Integer> batch = par.map(
                    Arrays.asList(1, 2),
                    i -> {
                        if (i == 1) {
                            throw new IllegalArgumentException();
                        }
                        return i;
                    },
                    OPTIONS.joinPolicy(JoinPolicy.AWAIT_ALL));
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
                .recordStats()
                .build()) {
            Par par = runtime.par(IO);
            BatchCombinedResult<Integer, Integer> reduced =
                    par.mapAndCombine(Arrays.asList(1, 2), i -> i, OPTIONS, runtime.par(combine), values -> {
                        throw new IllegalStateException();
                    });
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
            assertThat(stats.cancelledTasks()).isEqualTo(1);
            ParRuntimeStats.Counts batch = stats.scope("read", COMBINED_BATCH);
            assertThat(batch.tasks().successful()).isEqualTo(2);
            assertThat(batch.combine().failed(FailureCause.Kind.USER_CODE_FAILURE))
                    .isEqualTo(1);
            assertThat(stats.scope("lookup", GROUP).combine().cancelled(CancellationReason.Kind.ABORTED_BY_FAIL_FAST))
                    .isEqualTo(1);
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void winningRaceFreezesTwoOutstandingExecutionsEvenAfterCleanup() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(3);
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        try (ParRuntime runtime =
                ParRuntime.builder().register(IO, pool).recordStats("read").build()) {
            BatchRaceResult<Integer> result = runtime.par(IO)
                    .raceK(
                            1,
                            Arrays.asList(1, 2, 3),
                            i -> {
                                if (i == 3) {
                                    assertThat(Uninterruptibles.awaitUninterruptibly(entered, 3, TimeUnit.SECONDS))
                                            .isTrue();
                                } else {
                                    entered.countDown();
                                    assertThat(Uninterruptibles.awaitUninterruptibly(release, 10, TimeUnit.SECONDS))
                                            .isTrue();
                                }
                                return i;
                            },
                            BatchOptions.timeout("read", TIMEOUT).closeGrace(Duration.ZERO));
            assertThat(result.winnerValuesOrThrow()).containsExactly(3);
            assertThat(runtime.snapshot().unexitedExecutionSignals()).isEqualTo(1);
            release.countDown();
            runtime.close();
            assertThat(runtime.awaitQuiescence(TIMEOUT)).isTrue();
            assertThat(runtime.snapshot().unexitedExecutionSignals()).isZero();
            ParRuntimeStats stats = runtime.stats();
            ParRuntimeStats.Counts race = stats.scope("read", RACE);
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
}
