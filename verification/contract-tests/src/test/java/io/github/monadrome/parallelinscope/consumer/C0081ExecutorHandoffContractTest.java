package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0081")
class C0081ExecutorHandoffContractTest {

    // JUnit also shuts down the pools if interruption cuts short an explicit cleanup wait.
    @AutoClose("shutdownNow")
    private ThreadPoolExecutor bufferedPool;

    @AutoClose("shutdownNow")
    private ThreadPoolExecutor rejectingPool;

    @AutoClose("shutdownNow")
    private ExecutorService mapCaller;

    // CONTRACT-TDD-002 C-02
    @Test
    public void candidate002bufferedHandoffRunsAndRejectedHandoffFailsEntireSuffix() throws Exception {
        CountDownLatch enqueued = new CountDownLatch(1);
        ArrayBlockingQueue<Runnable> bufferedQueue = new ArrayBlockingQueue<Runnable>(1) {
            @Override
            public boolean offer(Runnable task) {
                boolean accepted = super.offer(task);
                if (accepted) {
                    enqueued.countDown();
                }
                return accepted;
            }
        };
        bufferedPool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, bufferedQueue);
        rejectingPool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new SynchronousQueue<Runnable>());
        rejectingPool.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        mapCaller = MoreExecutors.listeningDecorator(java.util.concurrent.Executors.newSingleThreadExecutor());
        ParRuntime runtime = null;
        CountDownLatch bufferedStarted = new CountDownLatch(1);
        CountDownLatch releaseBuffered = new CountDownLatch(1);
        CountDownLatch rejectingStarted = new CountDownLatch(1);
        CountDownLatch releaseRejecting = new CountDownLatch(1);

        try {
            ParId bufferedId = ParId.of("buffered");
            ParId rejectingId = ParId.of("rejecting");
            runtime = ParRuntime.builder()
                    .register(bufferedId, bufferedPool)
                    .register(rejectingId, rejectingPool)
                    .defaultPar(bufferedId)
                    .build();
            Par buffered = runtime.par(bufferedId);
            Par rejecting = runtime.par(rejectingId);

            bufferedPool.execute(() -> {
                bufferedStarted.countDown();
                try {
                    releaseBuffered.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(bufferedStarted.await(5, TimeUnit.SECONDS));

            AtomicInteger acceptedBodies = new AtomicInteger();
            Future<TaskBatchResult<Integer>> acceptedFuture =
                    mapCaller.submit(() -> buffered.batch(BatchOptions.timeout("accepted", Duration.ofSeconds(5))
                                    .closeGrace(Duration.ofSeconds(1)))
                            .map(Arrays.asList(1), value -> {
                                acceptedBodies.incrementAndGet();
                                return value + 41;
                            })
                            .runAll());

            assertTrue(enqueued.await(4, TimeUnit.SECONDS));
            assertEquals(1, bufferedQueue.size());
            assertEquals(0, acceptedBodies.get());
            releaseBuffered.countDown();
            TaskBatchResult<Integer> accepted = acceptedFuture.get(10, TimeUnit.SECONDS);
            assertEquals(ScopeTermination.Kind.SUCCESS, accepted.termination().kind());
            assertEquals(1, accepted.results().size());
            assertTrue(accepted.results().get(0).successful());
            assertEquals(
                    Integer.valueOf(42), accepted.results().get(0).termination().value());
            assertEquals(1, acceptedBodies.get());

            rejectingPool.execute(() -> {
                rejectingStarted.countDown();
                try {
                    releaseRejecting.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(rejectingStarted.await(5, TimeUnit.SECONDS));

            AtomicInteger rejectedBodies = new AtomicInteger();
            TaskBatchResult<Integer> rejected = rejecting
                    .batch(BatchOptions.timeout("rejected", Duration.ofSeconds(5))
                            .parallelism(3)
                            .closeGrace(Duration.ofSeconds(1)))
                    .map(Arrays.asList(1, 2, 3), value -> {
                        rejectedBodies.incrementAndGet();
                        return value;
                    })
                    .runAll();

            assertEquals(ScopeTermination.Kind.FAILED, rejected.termination().kind());
            assertNotNull(rejected.termination().failureCause());
            assertEquals(
                    FailureCause.Kind.SUBMISSION_REJECTED,
                    rejected.termination().failureCause().kind());
            assertEquals(3, rejected.results().size());
            for (ImmediateResult<Integer> element : rejected.results()) {
                assertFalse(element.successful());
                assertNotNull(element.failureCause());
                assertEquals(
                        FailureCause.Kind.SUBMISSION_REJECTED,
                        element.failureCause().kind());
            }
            assertEquals(0, rejectedBodies.get());
        } finally {
            releaseBuffered.countDown();
            releaseRejecting.countDown();
            if (runtime != null) {
                runtime.close();
                runtime.awaitQuiescence(Duration.ofSeconds(5));
            }
            mapCaller.shutdownNow();
            mapCaller.awaitTermination(5, TimeUnit.SECONDS);
            bufferedPool.shutdownNow();
            bufferedPool.awaitTermination(5, TimeUnit.SECONDS);
            rejectingPool.shutdownNow();
            rejectingPool.awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
