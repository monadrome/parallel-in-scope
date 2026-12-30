package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.DEADLINE_EXCEEDED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.LeanCancellationException;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import java.time.Duration;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0203")
class C0203OversizedTimedWaitContractTest extends DeadlineScopeFixture {
    @Test
    void oversizedTimedWaitReportsOrdinaryTimeoutThenCancellation() throws Exception {
        AtomicBoolean timedOut = new AtomicBoolean();
        AtomicBoolean acknowledged = new AtomicBoolean();
        AtomicReference<Duration> remaining = new AtomicReference<>();
        TaskGroupResult<Void> result = bounded(workers.submit(() -> runtime.group("wait", SHORT)
                .par(FIRST, inline, () -> {
                    try {
                        return Checkpoints.checkGet(SettableFuture.<Integer>create(), HUGE);
                    } catch (TimeoutException expected) {
                        timedOut.set(true);
                        remaining.set(Checkpoints.remaining().get());
                        try {
                            Checkpoints.checkpoint();
                        } catch (LeanCancellationException cancelled) {
                            acknowledged.set(true);
                            throw cancelled;
                        }
                    }
                    return 1;
                })
                .runAll()));
        assertTrue(timedOut.get());
        assertEquals(Duration.ZERO, remaining.get());
        assertTrue(acknowledged.get());
        cancelled(result.termination(), DEADLINE_EXCEEDED);
        cancelled(result.resultOf(FIRST), DEADLINE_EXCEEDED);
    }
}
