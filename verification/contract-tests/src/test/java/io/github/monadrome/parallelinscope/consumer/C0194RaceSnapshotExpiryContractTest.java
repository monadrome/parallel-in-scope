package io.github.monadrome.parallelinscope.consumer;

import io.github.monadrome.parallelinscope.BatchRaceResult;
import java.time.Duration;
import java.util.AbstractList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0194")
class C0194RaceSnapshotExpiryContractTest extends DeadlineScopeFixture {
    @Test
    void expiryWhileCopyingClosesTheRaceWithoutAnyEntry() throws Exception {
        List<Integer> slow = new AbstractList<Integer>() {
            @Override
            public Integer get(int index) {
                if (index == 0) {
                    // Spend the budget inside the copy. A spurious return must not shorten the delay.
                    long end = System.nanoTime() + Duration.ofMillis(15).toNanos();
                    long remaining;
                    while ((remaining = end - System.nanoTime()) > 0) {
                        LockSupport.parkNanos(remaining);
                    }
                }
                return index;
            }

            @Override
            public int size() {
                return 3;
            }
        };
        AtomicInteger calls = new AtomicInteger();
        BatchRaceResult<Integer> race = bounded(workers.submit(() -> inline.batch("copy", Duration.ofMillis(2))
                .parallelism(1)
                .map(slow, x -> calls.incrementAndGet())
                .raceK(2)));
        assertExpiredBeforeEntry(race, calls);
    }
}
