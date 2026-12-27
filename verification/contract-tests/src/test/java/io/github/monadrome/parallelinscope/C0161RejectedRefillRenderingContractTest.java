package io.github.monadrome.parallelinscope;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0161")
class C0161RejectedRefillRenderingContractTest {
    @Test
    void rejectedRefillPreservesSuccessAndFailsTheUnsubmittedTail() throws Exception {
        assertRejectedRefillWithoutRendering(true);
    }

    @Test
    void rejectedRefillDoesNotSilentlyRenderTheOriginalFailure() throws Exception {
        assertRejectedRefillWithoutRendering(false);
    }

    private void assertRejectedRefillWithoutRendering(boolean throwing) throws Exception {
        AtomicInteger messages = new AtomicInteger();
        AtomicInteger strings = new AtomicInteger();
        RejectedExecutionException rejection = new RejectedExecutionException() {
            @Override
            public String getMessage() {
                messages.incrementAndGet();
                if (throwing) {
                    throw new IllegalStateException();
                }
                return "rejected";
            }

            @Override
            public String toString() {
                strings.incrementAndGet();
                if (throwing) {
                    throw new IllegalStateException();
                }
                return "rejected";
            }
        };
        AtomicBoolean accepted = new AtomicBoolean();
        ThreadPoolExecutor executor =
                new ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>(), command -> {
                    Thread worker = new Thread(command, "refill-worker");
                    worker.setDaemon(true);
                    return worker;
                }) {
                    @Override
                    public void execute(Runnable command) {
                        if (!accepted.compareAndSet(false, true)) {
                            throw rejection;
                        }
                        super.execute(command);
                    }
                };
        ParId id = ParId.of("limited");
        ConcurrentLinkedQueue<Integer> entered = new ConcurrentLinkedQueue<>();
        try {
            ParRuntime runtime = ParRuntime.builder().register(id, executor).build();
            try {
                FutureTask<Void> check = new FutureTask<>(() -> {
                    assertEquals(0, messages.get());
                    assertEquals(0, strings.get());
                    TaskBatchResult<Integer> batch = runtime.par(id)
                            .batch("refill", Duration.ofSeconds(15))
                            .parallelism(1)
                            .joinPolicy(JoinPolicy.AWAIT_ALL)
                            .closeGrace(Duration.ofSeconds(5))
                            .map(List.of(10, 20, 30), input -> {
                                entered.add(input);
                                return input + 1;
                            })
                            .runAll();

                    assertTrue(batch.executionExitConfirmed());
                    assertTrue(batch.unexitedExecutions().isEmpty());
                    assertEquals(List.of(10), List.copyOf(entered));
                    assertEquals(3, batch.results().size());
                    assertEquals(Integer.valueOf(11), batch.results().get(0).valueOrThrow());
                    for (int index = 1; index < 3; index++) {
                        ImmediateResult<Integer> result = batch.results().get(index);
                        assertEquals(
                                TaskTermination.Kind.FAILED,
                                result.termination().kind());
                        FailureCause failure = Objects.requireNonNull(result.failureCause());
                        assertEquals(FailureCause.Kind.SUBMISSION_REJECTED, failure.kind());
                        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
                        Throwable cause = failure.cause();
                        while (cause != null && cause != rejection && seen.add(cause)) {
                            cause = cause.getCause();
                        }
                        assertTrue(cause == rejection, "missing original rejection at input " + index);
                    }
                    assertEquals(0, messages.get());
                    assertEquals(0, strings.get());
                    return null;
                });
                Thread caller = new Thread(check, "refill-caller");
                caller.setDaemon(true);
                caller.start();
                try {
                    check.get(30, TimeUnit.SECONDS);
                } finally {
                    check.cancel(true);
                }
            } finally {
                runtime.close();
                assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(5)));
            }
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
