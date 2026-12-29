package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.collect.ImmutableList;
import java.math.BigInteger;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** Checks deadline resolution against exact arithmetic in the caller's clock domain. */
class DeadlineResolutionPropertyTest {
    private static final BigInteger MAX_NANOS = BigInteger.valueOf(Long.MAX_VALUE);
    private static final BigInteger LAST_FINITE = MAX_NANOS.subtract(BigInteger.ONE);
    private static final ImmutableList<Long> READINGS = ImmutableList.of(
            Long.MIN_VALUE,
            Long.MIN_VALUE + 1,
            -2L,
            -1L,
            0L,
            1L,
            2L,
            Long.MAX_VALUE / 2,
            Long.MAX_VALUE - 2,
            Long.MAX_VALUE - 1,
            Long.MAX_VALUE);

    @Test
    void inheritedDeadlinePreservesTheCeilingAtEveryClockReading() {
        for (long now : READINGS) {
            for (long ceiling : READINGS) {
                assertThat(MultiTaskContext.resolveDeadlineNanos(null, ceiling, now))
                        .as("inherited, now=%s, ceiling=%s", now, ceiling)
                        .isEqualTo(ceiling);
            }
        }
    }

    @Test
    void explicitTimeoutRespectsBothTheFiniteLimitAndTheEnclosingDeadline() {
        Duration maxNanos = Duration.ofNanos(Long.MAX_VALUE);
        for (Duration timeout : ImmutableList.of(
                Duration.ofNanos(1),
                Duration.ofNanos(2),
                Duration.ofSeconds(1),
                maxNanos.minusNanos(1),
                maxNanos,
                maxNanos.plusNanos(1),
                Duration.ofSeconds(Long.MAX_VALUE))) {
            // A negative clock reading distinguishes saturating the duration before addition
            // from adding the full duration and then clamping only the sum.
            BigInteger nanos = BigInteger.valueOf(timeout.getSeconds())
                    .multiply(BigInteger.TEN.pow(9))
                    .add(BigInteger.valueOf(timeout.getNano()))
                    .min(MAX_NANOS);
            for (long now : READINGS) {
                BigInteger deadline = BigInteger.valueOf(now).add(nanos).min(LAST_FINITE);
                for (long ceiling : READINGS) {
                    assertThat(MultiTaskContext.resolveDeadlineNanos(timeout, ceiling, now))
                            .as("timeout=%s, now=%s, ceiling=%s", timeout, now, ceiling)
                            .isEqualTo(deadline.min(BigInteger.valueOf(ceiling)).longValueExact());
                }
            }
        }
    }
}
