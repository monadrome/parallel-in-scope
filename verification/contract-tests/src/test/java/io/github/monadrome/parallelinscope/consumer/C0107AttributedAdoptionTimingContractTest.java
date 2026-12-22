package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ParRuntimeStats;
import io.github.monadrome.parallelinscope.TaskExitObservation;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0107")
class C0107AttributedAdoptionTimingContractTest {
    @Test
    void keepsFullSamplesButOmitsBothSplitSamplesForTheAdoptedSource() throws Exception {
        String name = "mixed-adoption";
        ParId producerId = ParId.of("producer");
        ParId workerId = ParId.of("worker");
        ExecutorService producer = Executors.newSingleThreadExecutor();
        ExecutorService worker = MoreExecutors.newDirectExecutorService();
        SettableFuture<Integer> source = SettableFuture.create();
        CountDownLatch listenerRegistered = new CountDownLatch(1);
        ListenableFuture<Integer> adopted = new SimpleForwardingListenableFuture<Integer>(source) {
            @Override
            public void addListener(Runnable listener, Executor executor) {
                super.addListener(listener, executor);
                listenerRegistered.countDown();
            }
        };
        try (ParRuntime runtime = ParRuntime.builder()
                .recordTimings()
                .recordStats(name)
                .register(producerId, producer)
                .register(workerId, worker)
                .build()) {
            Future<Boolean> settlement =
                    producer.submit(() -> listenerRegistered.await(15, TimeUnit.SECONDS) && source.set(41));
            TaskGroupResult<Void> result = runtime.group(name, Duration.ofSeconds(30))
                    .closeGrace(Duration.ofSeconds(10))
                    .adopt(TaskKey.<Integer>named("adopted"), runtime.par(producerId), adopted)
                    .par(TaskKey.<Integer>named("ordinary"), runtime.par(workerId), () -> 1)
                    .runAll();

            assertTrue(settlement.get(10, TimeUnit.SECONDS));
            assertTrue(result.results().get("adopted").successful());
            assertTrue(result.results().get("ordinary").successful());
            assertNull(result.terminal());
            TaskExitObservation<?> adoptedExit = result.members().get("adopted");
            TaskExitObservation<?> ordinaryExit = result.members().get("ordinary");
            long available = (adoptedExit == null ? 0L : 1L) + (ordinaryExit == null ? 0L : 1L);
            long executorSamples = ordinaryExit == null ? 0L : 1L;
            long ordinaryWait =
                    ordinaryExit == null ? 0L : ordinaryExit.waitTime().toNanos();
            long wait = ordinaryWait
                    + (adoptedExit == null ? 0L : adoptedExit.waitTime().toNanos());
            long execution = (ordinaryExit == null
                            ? 0L
                            : ordinaryExit.executionTime().toNanos())
                    + (adoptedExit == null ? 0L : adoptedExit.executionTime().toNanos());

            ParRuntimeStats stats = runtime.stats();
            assertEquals(1L, stats.completedScopes());
            assertEquals(2L, stats.totalTasks());
            ParRuntimeStats.Counts counts = stats.scope(name, ParRuntimeStats.Kind.GROUP);
            assertEquals(2L, counts.tasks().successful());
            assertEquals(0L, counts.combine().total());
            assertEquals(0L, counts.timings().combine().untimed());
            ParRuntimeStats.TaskTimings timings = counts.timings().tasks();
            assertEquals(0L, timings.neverStarted());
            assertEquals(2L - available, timings.missingObservations());
            assertEquals(2L - available, timings.untimed());
            assertEquals(available, timings.waitDuration().count());
            assertEquals(available, timings.executionDuration().count());
            assertEquals((double) wait, timings.waitDuration().totalNanos());
            assertEquals((double) execution, timings.executionDuration().totalNanos());
            assertEquals(executorSamples, timings.preSubmissionDuration().count());
            assertEquals(executorSamples, timings.dispatchDuration().count());
            double preSubmission = timings.preSubmissionDuration().totalNanos();
            double dispatch = timings.dispatchDuration().totalNanos();
            assertTrue(preSubmission >= 0.0);
            assertTrue(dispatch >= 0.0);
            assertEquals((double) ordinaryWait, preSubmission + dispatch);
        } finally {
            producer.shutdownNow();
            worker.shutdownNow();
        }
    }
}
