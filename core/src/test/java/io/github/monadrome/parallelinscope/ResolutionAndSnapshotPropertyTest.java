package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.google.common.util.concurrent.MoreExecutors;
import java.math.BigInteger;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class ResolutionAndSnapshotPropertyTest {
    private static final UnitSpec INHERIT = BatchOptions.inheritTimeout("child").spec();

    @Test
    void resolutionRequiresAnActualSourceAndPreservesEvenExpiredCeilings() {
        for (long now : new long[] {-1, 0, 5, Long.MAX_VALUE}) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> MultiTaskContext.resolve(
                            MultiTaskContext.resolution(INHERIT, 1).resolutionTimeNanos(now)));
            for (long cap : new long[] {Long.MIN_VALUE, -1, 0, 4, 5, Long.MAX_VALUE}) {
                var child = MultiTaskContext.resolve(MultiTaskContext.resolution(INHERIT, 1)
                        .resolutionTimeNanos(now)
                        .deadlineCeilingNanos(cap));
                assertThat(child.deadlineNanos())
                        .as("now=%s, ceiling=%s", now, cap)
                        .isEqualTo(cap);
                assertThat(child.cancellationToken().deadlineNanos()).isEqualTo(cap);
            }
        }
    }

    @Test
    void cancellationParentSuppliesTheClockWhileStructuralParentSuppliesTheDefaultCeiling() {
        var executor = MoreExecutors.newDirectExecutorService();
        var id = ParId.of("origin");
        try (var runtime = ParRuntime.builder().register(id, executor).build()) {
            var caller = runtime.par(id);
            var structural = MultiTaskContext.resolve(MultiTaskContext.resolution(INHERIT, 1)
                    .deadlineCeilingNanos(30)
                    .ticker(new ManualClock().ticker())
                    .executor(caller));
            for (long tokenLimit : new long[] {10, 30, 50}) {
                ManualClock clock = new ManualClock();
                CancellationToken parent = new CancellationToken(null, tokenLimit, clock.ticker(), clock.scheduler());
                for (boolean reversed : List.of(false, true)) {
                    for (Long cap : new Long[] {null, 8L, 40L, Long.MAX_VALUE}) {
                        var request = MultiTaskContext.resolution(INHERIT, 1).ticker(new ManualClock().ticker());
                        if (reversed) request.cancellationParent(parent).structuralParent(structural);
                        else request.structuralParent(structural).cancellationParent(parent);
                        if (cap != null) request.deadlineCeilingNanos(cap);
                        var child = MultiTaskContext.resolve(request);
                        long expected = cap == null ? 30 : cap;
                        assertThat(child.parentExecutor())
                                .isSameAs(caller.executorRuntime().identity());
                        assertThat(child.structuralParent()).isSameAs(structural);
                        assertThat(child.deadlineNanos()).isEqualTo(expected);
                        CancellationToken token = child.cancellationToken();
                        assertThat(token.cancellationParent()).isSameAs(parent);
                        assertThat(token.ticker()).isSameAs(clock.ticker());
                        assertThat(token.timeoutScheduler()).isSameAs(clock.scheduler());
                        assertThat(token.deadlineNanos())
                                .as("limit=%s cap=%s reversed=%s", tokenLimit, cap, reversed)
                                .isEqualTo(Math.min(tokenLimit, expected));
                    }
                }
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void snapshotWidthUsesTheOriginalRequestAfterShrinkingAndGrowing() {
        var direct = MoreExecutors.newDirectExecutorService();
        var id = ParId.of("worker");
        try {
            for (boolean timed : List.of(false, true)) {
                var builder = ParRuntime.builder().register(id, direct);
                if (timed) builder.recordTimings();
                try (var runtime = builder.build()) {
                    for (int width : new int[] {1, 2, 7, Integer.MAX_VALUE}) {
                        var spec = BatchOptions.timeout("w", Duration.ofSeconds(1))
                                .parallelism(width)
                                .spec();
                        var original = MultiTaskContext.resolve(
                                MultiTaskContext.resolution(spec, 3).executor(runtime.par(id)));
                        for (int size : new int[] {0, 1, width - 1, width, Integer.MAX_VALUE}) {
                            var snapshot = original.forSnapshot(0).forSnapshot(size);
                            assertThat(snapshot.taskCount()).isEqualTo(size);
                            assertThat(snapshot.effectiveParallelism())
                                    .as("width=%s, size=%s", width, size)
                                    .isEqualTo(Math.min(width, size));
                            assertThat(snapshot.unitId()).isSameAs(original.unitId());
                            assertThat(snapshot.name()).isEqualTo("w");
                            assertThat(snapshot.cancellationToken()).isSameAs(original.cancellationToken());
                            assertThat(snapshot.deadlineNanos()).isEqualTo(original.deadlineNanos());
                            assertThat(snapshot.executor()).isSameAs(original.executor());
                            assertThat(snapshot.timingsEnabled()).isEqualTo(timed);
                            assertThat(original.taskCount()).isEqualTo(3);
                        }
                    }
                }
            }
        } finally {
            direct.shutdownNow();
        }
    }

    @Test
    void elapsedTimeSinceResolutionConsumesBudgetRegardlessOfClockSteps() {
        for (long step : new long[] {1, 2, 4, 8}) {
            var clock = new ManualClock();
            clock.advance(Duration.ofNanos(3));
            var spec = BatchOptions.timeout("scope", Duration.ofNanos(10)).spec();
            var context = MultiTaskContext.resolve(
                    MultiTaskContext.resolution(spec, 1).ticker(clock.ticker()).resolutionTimeNanos(1));
            for (long elapsed = 0; elapsed <= 16; elapsed += step) {
                assertThat(context.deadlineNanos()).isEqualTo(11L);
                assertThat(context.remaining())
                        .as("elapsed=%s, step=%s", elapsed, step)
                        .isEqualTo(Duration.ofNanos(Math.max(0, 8 - elapsed)));
                clock.advance(Duration.ofNanos(step));
            }
        }
    }

    @Test
    void finiteRemainingTimeIsInvariantUnderRepresentableTranslation() {
        for (long first : new long[] {Long.MIN_VALUE, -5, 0, 1, Long.MAX_VALUE - 2}) {
            for (long last : new long[] {Long.MIN_VALUE + 1, -1, 0, 4, Long.MAX_VALUE - 1}) {
                BigInteger distance = BigInteger.valueOf(last).subtract(BigInteger.valueOf(first));
                long expected = distance.max(BigInteger.ZERO)
                        .min(BigInteger.valueOf(Long.MAX_VALUE))
                        .longValueExact();
                for (long offset : new long[] {-5, -1, 0, 1, 5}) {
                    BigInteger start = BigInteger.valueOf(first).add(BigInteger.valueOf(offset));
                    BigInteger end = BigInteger.valueOf(last).add(BigInteger.valueOf(offset));
                    if (start.bitLength() > 63 || end.bitLength() > 63 || end.longValue() == Long.MAX_VALUE) continue;
                    assertThat(Deadlines.remaining(end.longValueExact(), start.longValueExact()))
                            .as("from=%s, until=%s, offset=%s", first, last, offset)
                            .isEqualTo(expected);
                }
            }
        }
    }

    @Test
    void equivalentNormalizedDurationsHaveTheSameSaturation() {
        for (long seconds : new long[] {-9223372037L, -9223372036L, 0, 9223372036L, 9223372037L}) {
            for (int nanos : new int[] {0, 145224191, 145224192, 854775807, 854775808, 999999999}) {
                long expected = BigInteger.valueOf(seconds)
                        .multiply(BigInteger.TEN.pow(9))
                        .add(BigInteger.valueOf(nanos))
                        .max(BigInteger.valueOf(Long.MIN_VALUE))
                        .min(BigInteger.valueOf(Long.MAX_VALUE))
                        .longValueExact();
                for (long borrow : new long[] {-1, 0, 1}) {
                    var duration = Duration.ofSeconds(seconds - borrow, nanos + borrow * 1_000_000_000L);
                    assertThat(Deadlines.saturatedNanos(duration))
                            .as("duration=%s, borrow=%s", duration, borrow)
                            .isEqualTo(expected);
                }
            }
        }
    }
}
