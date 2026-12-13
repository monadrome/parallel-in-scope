package io.github.monadrome.parallelinscope.consumer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Releasing a held mapper after a zero-grace return leaves the caller's exit snapshot unchanged. */
@Tag("C-0058")
class C0058CallerStopLateExitContractTest extends StoppedBatchFixture {

    @Test
    void callerStopFreezesMissingExitAcrossLateReturn() throws Exception {
        exercise(2, par -> {
            Future<TaskBatchResult<Integer>> call = map(par, options(2).closeGrace(Duration.ZERO), true);
            Runnable first = executor.takeAccepted();
            Runnable queued = executor.takeAccepted();
            Future<?> running = dispatch(first);
            assertTrue(mapperHeld.await(LIMIT, SECONDS), "mapper held before cancellation");
            int runningIndex = entered.get(0);
            assertTrue(finish(drivers.submit(() -> stop.set(null))));
            TaskBatchResult<Integer> batch = finish(call);
            callerStopped(batch, runningIndex);
            Map<String, Integer> pending = Map.copyOf(batch.unexitedExecutions());
            releaseMapper.countDown();
            finish(running);
            finish(dispatch(queued));
            assertFalse(holdExpired.get());
            callerStopped(batch, runningIndex);
            assertEquals(pending, batch.unexitedExecutions());
            effects(2, List.of(runningIndex));
        });
    }
}
