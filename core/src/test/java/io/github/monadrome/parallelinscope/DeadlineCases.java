package io.github.monadrome.parallelinscope;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.base.Ticker;
import java.math.BigInteger;
import java.util.List;

final class DeadlineCases {
    private DeadlineCases() {}

    static final long MAX = Long.MAX_VALUE;
    static final List<Long> EDGES = List.of(Long.MIN_VALUE, -3L, 0L, 1L, MAX - 2, MAX - 1, MAX);

    static final class Clock extends Ticker {
        long now;

        @Override
        public long read() {
            return now;
        }
    }

    static long distance(long deadline, long now) {
        if (deadline == MAX) return MAX;
        return BigInteger.valueOf(deadline)
                .subtract(BigInteger.valueOf(now))
                .max(BigInteger.ZERO)
                .min(BigInteger.valueOf(MAX))
                .longValueExact();
    }
}
