package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskExitObservation;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** A worker finishes the first command before the initial handoff returns. Each input still runs once. */
@Tag("C-0041")
class C0041OverlappingRefillContractTest extends WindowFixture {

    @Test
    void completionBeforeExecuteReturnsKeepsWindowMoving() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicIntegerArray entries = new AtomicIntegerArray(4);
        AtomicReference<Thread> firstRunner = new AtomicReference<>();
        AtomicReference<Thread> initialSubmitter = new AtomicReference<>();
        Par par = runtime(executor(command -> {
                    if (calls.getAndIncrement() == 0) {
                        initialSubmitter.set(Thread.currentThread());
                        try {
                            get(worker.submit(() -> {
                                firstRunner.set(Thread.currentThread());
                                command.run();
                            }));
                        } catch (Exception ex) {
                            throw new AssertionError("finish accepted work before returning from execute", ex);
                        }
                    } else {
                        command.run();
                    }
                }))
                .defaultPar();
        TaskBatchResult<Integer> result = get(caller.submit(() -> par.map(
                List.of(1, 2, 3, 4),
                i -> {
                    entries.incrementAndGet(i - 1);
                    return i;
                },
                options(1))));
        assertNotSame(initialSubmitter.get(), firstRunner.get());
        assertEquals(List.of(1, 2, 3, 4), result.valuesOrThrow());
        assertEquals(4, calls.get());
        for (int i = 0; i < 4; i++) assertEquals(1, entries.get(i));
    }
}

/** Each test owns its executors and checks runtime quiescence after stopping them. */
abstract class WindowFixture {
    static final Duration BUDGET = Duration.ofMinutes(2);
    static final int WAIT = 10;
    final ExecutorService caller = Executors.newSingleThreadExecutor();
    final ExecutorService worker = Executors.newSingleThreadExecutor();
    final ExecutorService direct = MoreExecutors.newDirectExecutorService();
    private final List<ParRuntime> runtimes = new ArrayList<>();

    ExecutorService executor(Consumer<Runnable> accept) {
        return new ForwardingExecutorService() {
            @Override
            protected ExecutorService delegate() {
                return direct;
            }

            @Override
            public void execute(Runnable command) {
                accept.accept(command);
            }
        };
    }

    ParRuntime runtime(ExecutorService elementExecutor) {
        ParId elements = ParId.of("elements");
        ParRuntime runtime = ParRuntime.builder()
                .register(elements, elementExecutor)
                .register(ParId.of("inline"), direct)
                .defaultPar(elements)
                .build();
        runtimes.add(runtime);
        return runtime;
    }

    @AfterEach
    void close() throws InterruptedException {
        for (ParRuntime runtime : runtimes) {
            runtime.close();
        }
        caller.shutdownNow();
        worker.shutdownNow();
        direct.shutdownNow();
        assertTrue(caller.awaitTermination(WAIT, TimeUnit.SECONDS));
        assertTrue(worker.awaitTermination(WAIT, TimeUnit.SECONDS));
        for (ParRuntime runtime : runtimes) {
            assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(WAIT)));
        }
    }

    static BatchOptions options(int parallelism) {
        return BatchOptions.timeout("batch", BUDGET).parallelism(parallelism).joinPolicy(JoinPolicy.AWAIT_ALL);
    }

    static void await(CountDownLatch gate, String name) throws InterruptedException {
        assertTrue(gate.await(WAIT, TimeUnit.SECONDS), name);
    }

    static <T> T get(Future<T> future) throws Exception {
        return future.get(WAIT, TimeUnit.SECONDS);
    }

    static Runnable next(BlockingQueue<Runnable> handoffs) throws InterruptedException {
        Runnable command = handoffs.poll(WAIT, TimeUnit.SECONDS);
        assertNotNull(command, "next registered handoff");
        return command;
    }

    static void cancelled(ImmediateResult<?> task, CancellationReason.Kind kind) {
        assertEquals(TaskTermination.Kind.CANCELLED, task.termination().kind());
        assertEquals(kind, task.cancellationReason().kind());
    }

    static void cancelled(ScopeTermination scope, CancellationReason.Kind kind) {
        assertEquals(ScopeTermination.Kind.CANCELLED, scope.kind());
        assertEquals(kind, scope.cancellationReason().kind());
    }

    static void sameObservation(ImmediateResult<?> result, TaskExitObservation<?> exit) {
        assertNotNull(exit);
        TaskTermination<?> seen = exit.termination();
        assertEquals(result.termination().kind(), seen.kind());
        switch (seen.kind()) {
            case FAILED:
                assertEquals(result.failureCause().kind(), seen.failureCause().kind());
                assertSame(result.failureCause().cause(), seen.failureCause().cause());
                break;
            case CANCELLED:
                assertEquals(
                        result.cancellationReason().kind(),
                        seen.cancellationReason().kind());
                assertEquals(
                        result.cancellationReason().source(),
                        seen.cancellationReason().source());
                break;
            default:
                assertEquals(result.termination().value(), seen.value());
        }
    }

    static final class HeldExecution {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch interrupted = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch left = new CountDownLatch(1);
        final AtomicBoolean acknowledged = new AtomicBoolean();

        int run() {
            try {
                entered.countDown();
                try {
                    if (!release.await(WAIT * 3L, TimeUnit.SECONDS)) {
                        throw new AssertionError("execution was never interrupted or released");
                    }
                } catch (InterruptedException expected) {
                    interrupted.countDown();
                    if (!com.google.common.util.concurrent.Uninterruptibles.awaitUninterruptibly(
                            release, WAIT * 3L, TimeUnit.SECONDS)) {
                        throw new AssertionError("execution release timed out");
                    }
                    try {
                        Checkpoints.checkpoint();
                    } catch (CancellationException acknowledgedCancellation) {
                        acknowledged.set(true);
                        throw acknowledgedCancellation;
                    }
                }
                return 9;
            } finally {
                left.countDown();
            }
        }
    }
}
