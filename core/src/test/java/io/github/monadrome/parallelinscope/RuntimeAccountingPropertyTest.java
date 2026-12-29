package io.github.monadrome.parallelinscope;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.ParRuntimeStats.Kind;
import io.github.monadrome.parallelinscope.ParRuntimeStats.SizeBucket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class RuntimeAccountingPropertyTest {
    private static final ParId ID = ParId.of("worker");
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private final ExecutorService direct = MoreExecutors.newDirectExecutorService();

    @AfterEach
    void shutdown() {
        direct.shutdownNow();
    }

    @Test
    void operationNamesAreCopiedAndRoutedByExactNameAndKind() {
        for (boolean first : List.of(false, true)) {
            String[] names = {"Read", "read"};
            var builder = ParRuntime.builder().register(ID, direct);
            if (first) builder.recordTimings();
            builder.recordStats(names);
            names[1] = "mutated";
            if (!first) builder.recordTimings();
            assertThatIllegalStateException().isThrownBy(builder::recordTimings);
            assertThatIllegalStateException().isThrownBy(builder::recordStats);
            try (var runtime = builder.build()) {
                var par = runtime.par(ID);
                var stats = runtime.stats();
                int other = 0;
                for (String name : List.of("Read", "read", "READ", "extra", "mutated")) {
                    boolean configured = name.equals("Read") || name.equals("read");
                    String bucket = configured ? name : "other";
                    int count = configured ? 1 : ++other;
                    // Check each prefix before all destinations have the same totals.
                    par.batch(name, TIMEOUT).map(List.of(1, 2), i -> i).runAll().orThrow();
                    checkBucket(stats, bucket, Kind.BATCH, count);
                    runtime.group(name, TIMEOUT).runAll().orThrow();
                    checkBucket(stats, bucket, Kind.GROUP, count);
                    par.batch(name, TIMEOUT).map(List.of(1), i -> i).raceK(1).winnerValuesOrThrow();
                    checkBucket(stats, bucket, Kind.RACE, count);
                    par.batch(name, TIMEOUT)
                            .map(List.of(1), i -> i)
                            .combine(par, values -> values.get(0))
                            .runAll()
                            .orThrow();
                    checkBucket(stats, bucket, Kind.COMBINED_BATCH, count);
                }
                assertThat(stats.operations()).containsExactlyInAnyOrder("Read", "read", "other");
                for (Kind kind : Kind.values()) {
                    assertThat(stats.scope("READ", kind)).isSameAs(stats.scope("other", kind));
                    assertThat(stats.scope("mutated", kind)).isSameAs(stats.scope("extra", kind));
                    for (String key : stats.operations()) {
                        long expected = key.equals("other") ? 3 : 1;
                        checkBucket(stats, key, kind, expected);
                    }
                }
                assertThat(stats.completedScopes()).isEqualTo(20);
                assertThat(stats.totalTasks()).isEqualTo(25);
            }
        }
    }

    private static void checkBucket(ParRuntimeStats stats, String name, Kind kind, long expected) {
        var counts = stats.scope(name, kind);
        assertThat(counts.confirmed().successful())
                .as("name=%s kind=%s", name, kind)
                .isEqualTo(expected);
        assertThat(counts.timings().scopeDuration().count()).isEqualTo(expected);
        assertThat(counts.timings().cleanupDuration().count()).isEqualTo(expected);
    }

    @Test
    void frozenResultsCountOnceAcrossInstrumentationModes() {
        for (int mode = 0; mode < 3; mode++) {
            var clock = new ManualClock();
            clock.advance(Duration.ofNanos(1));
            var builder = ParRuntime.builder()
                    .register(ID, direct)
                    .ticker(clock.ticker())
                    .timeoutScheduler(clock.scheduler());
            if (mode == 1) builder.recordStats("read");
            if (mode == 2) builder.recordTimings().recordStats("read");
            try (var runtime = builder.build()) {
                var par = runtime.par(ID);
                assertThatIllegalArgumentException()
                        .isThrownBy(() -> par.batch("read", TIMEOUT)
                                .map(List.of(1), x -> x)
                                .raceK(0));
                var options = BatchOptions.timeout("read", TIMEOUT).joinPolicy(JoinPolicy.AWAIT_ALL);
                List<Integer> calls = new ArrayList<>();
                for (int mask = 0; mask < 8; mask++) {
                    int failures = mask;
                    var result = par.batch(options)
                            .map(List.of(0, 1, 2), i -> {
                                calls.add(i);
                                if ((failures & (1 << i)) != 0) throw new IllegalArgumentException("index " + i);
                                return i + 1;
                            })
                            .runAll();
                    assertThat(calls).as("mode=%s mask=%s", mode, mask).containsExactly(0, 1, 2);
                    calls.clear();
                    for (int read = 0; read < 2; read++) {
                        assertThat(result.termination().successful()).isEqualTo(mask == 0);
                        for (int i = 0; i < 3; i++) {
                            var item = result.results().get(i);
                            if ((mask & (1 << i)) == 0)
                                assertThat(item.termination().value()).isEqualTo(i + 1);
                            else
                                assertThat(item.throwable())
                                        .isInstanceOf(IllegalArgumentException.class)
                                        .hasMessage("index " + i);
                        }
                    }
                }
                var stopped = SettableFuture.create();
                stopped.set(null);
                var cancelled = par.batch(options.cancelOn(stopped))
                        .map(List.of(1), calls::add)
                        .runAll();
                assertThat(cancelled.termination().kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
                assertThat(calls).isEmpty();
                runtime.close();
                if (mode == 0) {
                    assertThatIllegalStateException().isThrownBy(runtime::stats);
                    continue;
                }
                var stats = runtime.stats();
                assertThat(stats.completedScopes()).isEqualTo(9);
                assertThat(stats.successfulScopes()).isOne();
                assertThat(stats.failedScopes()).isEqualTo(7);
                assertThat(stats.cancelledScopes()).isOne();
                assertThat(stats.totalTasks()).isEqualTo(25);
                assertThat(stats.successfulTasks()).isEqualTo(12);
                assertThat(stats.failedTasks()).isEqualTo(12);
                assertThat(stats.cancelledTasks()).isOne();
                var counts = stats.scope("read", Kind.BATCH);
                if (mode == 1) assertThatIllegalStateException().isThrownBy(counts::timings);
                else {
                    var timings = counts.timings();
                    assertThat(timings.scopeDuration().count()).isEqualTo(9);
                    assertThat(timings.cleanupDuration().count()).isEqualTo(9);
                    assertThat(timings.cleanupDuration().totalNanos())
                            .isBetween(0.0, timings.scopeDuration().totalNanos());
                }
            }
        }
    }

    @Test
    void declaredSlotsSelectExactlyOneSizeBucketIncludingSkippedCombines() {
        for (boolean terminal : List.of(false, true)) {
            try (var runtime =
                    ParRuntime.builder().register(ID, direct).recordTimings().build()) {
                var par = runtime.par(ID);
                var counts = runtime.stats().scope("sizes", terminal ? Kind.COMBINED_BATCH : Kind.BATCH);
                for (int size : new int[] {0, 1, 2, 3, 4, 5, 15, 16, 17, 63, 64, 65}) {
                    if (terminal && size == 0) continue;
                    var before = new EnumMap<SizeBucket, Long>(SizeBucket.class);
                    for (var bucket : SizeBucket.values()) before.put(bucket, counts.size(bucket));
                    var batch = par.batch("sizes", TIMEOUT).map(Collections.nCopies(size, 1), i -> {
                        if (terminal) throw new IllegalStateException("skip");
                        return i;
                    });
                    if (terminal) {
                        var result = batch.combine(par, values -> values.size()).runAll();
                        assertThat(result.terminalResult().termination().kind())
                                .isEqualTo(TaskTermination.Kind.CANCELLED);
                    } else batch.runAll().orThrow();
                    int slots = size + (terminal ? 1 : 0);
                    String range = slots == 0
                            ? "0"
                            : slots == 1
                                    ? "1"
                                    : slots <= 4 ? "2-4" : slots <= 16 ? "5-16" : slots <= 64 ? "17-64" : "65+";
                    for (var bucket : SizeBucket.values()) {
                        assertThat(counts.size(bucket) - requireNonNull(before.get(bucket)))
                                .as("slots=%s bucket=%s", slots, bucket)
                                .isEqualTo(bucket.range().equals(range) ? 1 : 0);
                    }
                }
                if (terminal) {
                    assertThat(counts.combine().cancelled()).isEqualTo(11);
                    assertThat(counts.timings().combine().untimed()).isEqualTo(11);
                }
            }
        }
    }

    @Test
    void winningRaceCountsOrdinaryFailuresAndAdoptedMembersHaveNoDispatchTime() {
        try (var runtime =
                ParRuntime.builder().register(ID, direct).recordTimings().build()) {
            var par = runtime.par(ID);
            Set<TaskId> identities = new HashSet<>();
            for (int i = 1; i <= 4; i++) {
                var race = par.batch("race", TIMEOUT)
                        .parallelism(1)
                        .map(List.of(0, 1), v -> {
                            if (v == 0) throw new IllegalStateException("candidate");
                            return v;
                        })
                        .raceK(1);
                assertThat(race.winnerIndices()).containsExactly(1);
                assertThat(race.results().get(0).throwable()).isInstanceOf(IllegalStateException.class);
                var candidateId =
                        requireNonNull(requireNonNull(race.completions().get(0)).unitId());
                assertThat(identities.add(candidateId)).isTrue();
                assertThat(requireNonNull(race.completions().get(1)).unitId()).isEqualTo(candidateId);
                var group = runtime.group("group", TIMEOUT)
                        .adopt(TaskKey.named("source"), Futures.immediateFuture(i))
                        .par(TaskKey.named("local"), par, () -> 1)
                        .combineValues(TaskKey.named("last"), par, values -> 2)
                        .runAll()
                        .orThrow();
                assertThat(identities.add(group.groupId())).isTrue();
                var local = requireNonNull(group.members().get("local"));
                var adopted = requireNonNull(group.members().get("source"));
                assertThat(identities.add(requireNonNull(local.unitId()))).isTrue();
                assertThat(identities.add(
                                requireNonNull(requireNonNull(group.terminal()).unitId())))
                        .isTrue();
                assertThat(adopted.handoffTimeNanos()).isNull();
                var stats = runtime.stats();
                assertThat(stats.totalTasks()).isEqualTo(5L * i);
                assertThat(stats.successfulTasks()).isEqualTo(4L * i);
                assertThat(stats.failedTasks()).isEqualTo(i);
                assertThat(stats.successfulScopes()).isEqualTo(2L * i);
                var tasks = stats.scope("group", Kind.GROUP).timings().tasks();
                assertThat(tasks.waitDuration().count()).isEqualTo(2L * i);
                assertThat(tasks.dispatchDuration().count()).isEqualTo(i);
                assertThat(tasks.preSubmissionDuration().count()).isEqualTo(i);
                assertThat(stats.scope("group", Kind.GROUP).combine().successful())
                        .isEqualTo(i);
            }
        }
    }

    @Test
    void independentTimingSegmentsCountZeroDurationsAndDistinguishMissingSamples() {
        var stats = new ParRuntimeStats(ImmutableSet.of("other"), true);
        var counts = stats.scope("sample", Kind.BATCH);
        var unit = TaskId.unit("u");
        int runs = 0;
        long preTotal = 0;
        long dispatchTotal = 0;
        long executionTotal = 0;
        for (long pre : new long[] {0, 1, 3}) {
            for (long dispatch : new long[] {0, 2, 6}) {
                for (long execution : new long[] {0, 1, 5}) {
                    long submit = -20;
                    long start = submit + pre + dispatch;
                    var started = TaskExitObservation.snapshot(
                            "b",
                            unit,
                            0,
                            submit,
                            submit + pre,
                            start,
                            start + execution,
                            TaskTermination.success(1),
                            1,
                            null);
                    var absent = TaskExitObservation.<Integer>snapshot(
                            "b",
                            unit,
                            1,
                            submit,
                            0,
                            0,
                            TaskTermination.cancelled(CancellationReason.cancelledByCaller("b")),
                            null,
                            null);
                    List<TaskExitObservation<Integer>> observations = new ArrayList<>(List.of(started, absent));
                    observations.add(null);
                    var cancelled = ImmediateResult.<Integer>cancelled(
                            CancellationReason.cancelledByCaller("b"),
                            new java.util.concurrent.CancellationException());
                    var batch = new TaskBatchResult<>(
                            "b",
                            List.of(ImmediateResult.succeeded(1), cancelled, cancelled),
                            observations,
                            Map.of("b", 1));
                    counts.record(batch, new ScopeTiming());
                    runs++;
                    preTotal += pre;
                    dispatchTotal += dispatch;
                    executionTotal += execution;
                    var samples = counts.timings().tasks();
                    assertThat(samples.missingObservations()).isEqualTo(runs);
                    assertThat(samples.neverStarted()).isEqualTo(runs);
                    assertThat(samples.untimed()).isEqualTo(2L * runs);
                    assertThat(samples.waitDuration().count()).isEqualTo(runs);
                    assertThat(samples.executionDuration().count()).isEqualTo(runs);
                    assertThat(samples.preSubmissionDuration().count()).isEqualTo(runs);
                    assertThat(samples.dispatchDuration().count()).isEqualTo(runs);
                    assertThat(samples.preSubmissionDuration().totalNanos()).isEqualTo((double) preTotal);
                    assertThat(samples.dispatchDuration().totalNanos()).isEqualTo((double) dispatchTotal);
                    assertThat(samples.waitDuration().totalNanos()).isEqualTo((double) (preTotal + dispatchTotal));
                    assertThat(samples.executionDuration().totalNanos()).isEqualTo((double) executionTotal);
                }
            }
        }
    }

    @Test
    void eachUnconfirmedRunContributesOneScopeAndItsOwnOutstandingMultiplicity() {
        var stats = new ParRuntimeStats(ImmutableSet.of("a", "other"), false);
        long pending = 0;
        long runs = 0;
        long total = 0;
        for (String name : List.of("a", "b", "a")) {
            for (int count : new int[] {0, 3, 1, 2}) {
                var reason = CancellationReason.cancelledByCaller(name);
                var item = ImmediateResult.<Integer>cancelled(reason, new java.util.concurrent.CancellationException());
                var batch = new TaskBatchResult<>(
                        name,
                        Collections.nCopies(3, item),
                        Collections.nCopies(3, null),
                        count == 0 ? Map.of() : Map.of(name, count));
                stats.scope(name, Kind.BATCH).record(batch, null);
                total++;
                if (count > 0) runs++;
                pending += count;
                assertThat(stats.completedScopes()).isEqualTo(total);
                assertThat(stats.unconfirmedScopes()).isEqualTo(runs);
                assertThat(stats.unconfirmedExits()).isEqualTo(pending);
                assertThat(stats.cancelledTasks()).isEqualTo(total * 3);
            }
        }
        assertThat(stats.scope("a", Kind.BATCH).unconfirmedExits()).isEqualTo(12);
        assertThat(stats.scope("other", Kind.BATCH).unconfirmedExits()).isEqualTo(6);
    }
}
