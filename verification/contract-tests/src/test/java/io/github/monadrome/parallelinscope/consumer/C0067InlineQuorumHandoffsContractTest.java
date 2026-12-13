package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** An inline win stops the initial window and keeps the held command from entering its mapper. */
@Tag("C-0067")
class C0067InlineQuorumHandoffsContractTest extends InlineHandoffFixture {

    @Test
    void wc02InlineRaceWinStopsInitialHandoffsAndSuppressesHeldMapper() {
        Probe executor = new Probe(true);
        Thread caller = Thread.currentThread();
        List<Integer> entries = new CopyOnWriteArrayList<>();
        try (ParRuntime rt = runtime(executor)) {
            BatchRaceResult<Integer> race = rt.defaultPar()
                    .raceK(
                            1,
                            INPUT,
                            value -> {
                                entries.add(value);
                                return value;
                            },
                            options("held-candidate", 3));

            assertEquals(Arrays.asList(caller, caller), executor.handoffs);
            assertEquals(ScopeTermination.Kind.SUCCESS, race.termination().kind());
            assertEquals(Collections.singletonList(1), race.winnerIndices());
            assertEquals(Collections.singletonList(1), race.winnerValuesOrThrow());
            assertEquals(INPUT.size(), race.results().size());
            ImmediateResult<Integer> first = race.results().get(0);
            assertEquals(TaskTermination.Kind.CANCELLED, first.termination().kind());
            assertEquals(
                    CancellationReason.Kind.QUORUM_REACHED,
                    first.cancellationReason().kind());

            Runnable pending = executor.held.getAndSet(null);
            assertNotNull(pending);
            pending.run();
            assertEquals(Collections.singletonList(1), entries);
            assertEquals(2, executor.handoffs.size());
        } finally {
            executor.shutdownNow();
        }
    }
}
