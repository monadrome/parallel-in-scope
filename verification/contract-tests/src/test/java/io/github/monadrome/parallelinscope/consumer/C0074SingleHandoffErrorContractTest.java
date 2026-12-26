package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.google.common.util.concurrent.ListenableFuture;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** A single rejected input keeps the handoff error in both the position and scope when a direct listener throws. */
@Tag("C-0074")
class C0074SingleHandoffErrorContractTest extends SingleRefusalFixture {

    @Test
    void rc01InitialHandoffErrorSurvivesThrowingCompletionListener() throws Exception {
        RejectOnce worker = new RejectOnce(0, true);
        AtomicInteger mapperCalls = new AtomicInteger();
        TaskBatchResult<Integer> batch = map(worker, JoinPolicy.FAIL_FAST, 1, i -> mapperCalls.incrementAndGet());

        assertEquals(0, mapperCalls.get());
        assertEquals(1, batch.results().size());
        assertRejectedPosition(batch, 0, worker.handoff);
        assertEquals(ScopeTermination.Kind.FAILED, batch.termination().kind());
        assertRejected(batch.termination().failureCause(), worker.handoff);
        assertListenerRan(worker);
    }
}

/** Accepts subsequent submissions so an erroneous retry can enter the mapper. The caller watchdog precedes the batch deadline. */
abstract class SingleRefusalFixture {
    static final long WAIT_SECONDS = 10;
    static final ThreadFactory DAEMON = task -> {
        Thread thread = new Thread(task);
        thread.setDaemon(true);
        return thread;
    };

    static final class RejectOnce extends ThreadPoolExecutor {
        final AssertionError handoff = new AssertionError("handoff rejected");
        final AssertionError listenerFailure = new AssertionError("listener failed");
        final AtomicInteger listenerCalls = new AtomicInteger();
        final AtomicInteger submissions = new AtomicInteger();
        final int rejectAt;
        final boolean installListener;
        volatile boolean listenerInstalled;

        RejectOnce(int rejectAt, boolean installListener) {
            super(1, 1, 0L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), DAEMON);
            this.rejectAt = rejectAt;
            this.installListener = installListener;
        }

        @Override
        public void execute(Runnable command) {
            if (submissions.getAndIncrement() == rejectAt) {
                if (installListener && command instanceof ListenableFuture<?>) {
                    ((ListenableFuture<?>) command)
                            .addListener(
                                    () -> {
                                        listenerCalls.incrementAndGet();
                                        throw listenerFailure;
                                    },
                                    Runnable::run);
                    listenerInstalled = true;
                }
                throw handoff;
            }
            super.execute(command);
        }
    }

    static TaskBatchResult<Integer> map(
            RejectOnce worker, JoinPolicy policy, int size, Function<Integer, Integer> mapper) throws Exception {
        ExecutorService caller = Executors.newSingleThreadExecutor(DAEMON);
        ParId id = ParId.of("releasecheck");
        try (ParRuntime runtime =
                ParRuntime.builder().register(id, worker).defaultPar(id).build()) {
            List<Integer> inputs = new ArrayList<>();
            for (int i = 0; i < size; i++) {
                inputs.add(i);
            }
            BatchOptions options = BatchOptions.timeout("batch", Duration.ofHours(1))
                    .parallelism(1)
                    .joinPolicy(policy);
            Future<TaskBatchResult<Integer>> call = caller.submit(() ->
                    runtime.defaultPar().batch(options).map(inputs, mapper).runAll());
            try {
                return call.get(WAIT_SECONDS, TimeUnit.SECONDS);
            } finally {
                call.cancel(true);
            }
        } finally {
            caller.shutdownNow();
            worker.shutdownNow();
            caller.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS);
            worker.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS);
        }
    }

    static void assertRejected(FailureCause failure, Throwable handoff) {
        assertEquals(FailureCause.Kind.SUBMISSION_REJECTED, failure.kind());
        Throwable wrapper = failure.cause();
        assertNotNull(wrapper);
        assertEquals("SubmissionException", wrapper.getClass().getSimpleName());
        assertSame(handoff, wrapper.getCause());
    }

    static void assertRejectedPosition(TaskBatchResult<Integer> batch, int index, Throwable handoff) {
        ImmediateResult<Integer> result = batch.results().get(index);
        assertEquals(TaskTermination.Kind.FAILED, result.termination().kind());
        assertRejected(result.failureCause(), handoff);
    }

    static void assertListenerRan(RejectOnce worker) {
        assumeTrue(worker.listenerInstalled, "Rejected command did not expose Guava's public listener interface");
        assertEquals(1, worker.listenerCalls.get());
    }
}
