package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The outer worker synchronously awaits its child. A buffer holds the child behind that
 * worker. Direct handoff leaves growth and saturation behavior to the executor.
 */
class NestedSamePoolAdmissionTest {

    private static final Duration DEADLINE = Duration.ofSeconds(2);
    private static final Duration EXIT_WAIT = Duration.ofSeconds(10);

    private final List<ExecutorService> pools = new ArrayList<>();
    private final List<ParRuntime> runtimes = new ArrayList<>();

    @AfterEach
    void shutDown() {
        for (ParRuntime runtime : runtimes) {
            runtime.close();
        }
        for (ExecutorService pool : pools) {
            pool.shutdownNow();
        }
    }

    private Par oneCoreWorker(int maximumPoolSize, BlockingQueue<Runnable> queue, RejectedExecutionHandler handler) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, maximumPoolSize, 1L, TimeUnit.MINUTES, queue, handler);
        pools.add(pool);
        ParRuntime runtime =
                ParRuntime.builder().register(ParId.of("shared"), pool).build();
        runtimes.add(runtime);
        return runtime.par(ParId.of("shared"));
    }

    /**
     * Runs one outer element that runs one inner element on the same pool, records the outer worker's
     * thread name, and returns the inner result, whose value is the thread that ran the inner element.
     */
    private static ImmediateResult<String> nestedOnSamePool(Par par, AtomicReference<@Nullable String> outerThread) {
        AtomicReference<@Nullable ImmediateResult<String>> inner = new AtomicReference<>();
        TaskBatchResult<?> unused = par.batch("outer", DEADLINE)
                .map(Collections.singletonList("outer"), outer -> {
                    outerThread.set(Thread.currentThread().getName());
                    ImmediateResult<String> result = par.batchInheriting("inner")
                            .map(
                                    Collections.singletonList("inner"),
                                    value -> Thread.currentThread().getName())
                            .runAll()
                            .results()
                            .get(0);
                    inner.set(result);
                    return outer;
                })
                .runAll();
        // A deadline ends the outer element by its token before its execution returns from the nested
        // map, so the inner result is published after the outer map may already have returned.
        await().atMost(EXIT_WAIT).until(() -> inner.get() != null);
        return Objects.requireNonNull(inner.get());
    }

    @Test
    void aBufferedInnerElementQueuesBehindTheBlockedWorkerUntilTheDeadline() {
        Par par = oneCoreWorker(2, new ArrayBlockingQueue<>(4), new ThreadPoolExecutor.AbortPolicy());

        ImmediateResult<String> inner = nestedOnSamePool(par, new AtomicReference<>());

        assertThat(inner.termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
        CancellationReason reason = inner.termination().cancellationReason();
        assertThat(reason).isNotNull();
        assertThat(reason.kind()).isEqualTo(CancellationReason.Kind.DEADLINE_EXCEEDED);
        assertThat(par.runtime().executorDependencyReport().cyclicComponents()).hasSize(1);
    }

    @Test
    void childDeadlineExpiresWhileTheChildIsQueuedAndTheParentCanStillReturn() throws Exception {
        ManualClock clock = new ManualClock();
        ArrayBlockingQueue<Runnable> queue = new ArrayBlockingQueue<>(1);
        ExecutorService worker = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS, queue);
        ExecutorService caller = Executors.newSingleThreadExecutor();
        pools.add(worker);
        pools.add(caller);
        ParId id = ParId.of("shared");
        ParRuntime runtime = ParRuntime.builder()
                .register(id, worker)
                .ticker(clock.ticker())
                .timeoutScheduler(clock.scheduler())
                .build();
        runtimes.add(runtime);
        Par par = runtime.par(id);
        SettableFuture<String> cleanup = SettableFuture.create();
        Future<TaskBatchResult<Integer>> parent = caller.submit(() -> par.batch("parent", DEADLINE.multipliedBy(2))
                .cancelOn(cleanup)
                .map(
                        Collections.singletonList(1),
                        value -> par.batch("child", DEADLINE)
                                .map(Collections.singletonList(value), item -> item + 1)
                                .runAll())
                .runAll()
                .valuesOrThrow()
                .get(0));

        TaskBatchResult<Integer> result;
        try {
            // Only the child goes through the queue. The parent holds the sole worker.
            await().atMost(EXIT_WAIT).until(() -> !queue.isEmpty());
            assertThat(parent.isDone()).isFalse();
            clock.advance(DEADLINE);
            result = parent.get(EXIT_WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } finally {
            // An early assertion failure leaves the manual clock stopped.
            cleanup.set("test finished");
        }
        assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
        CancellationReason reason = result.termination().cancellationReason();
        assertThat(reason).isNotNull();
        assertThat(reason.kind()).isEqualTo(CancellationReason.Kind.DEADLINE_EXCEEDED);
        assertThat(result.completions())
                .singleElement()
                .satisfies(exit -> assertThat(exit.startTimeNanos()).isZero());
    }

    @Test
    void directHandoffBelowTheMaximumGrowsAWorkerAndTheInnerElementSucceeds() {
        Par par = oneCoreWorker(2, new SynchronousQueue<>(), new ThreadPoolExecutor.AbortPolicy());

        AtomicReference<@Nullable String> outerThread = new AtomicReference<>();

        ImmediateResult<String> inner = nestedOnSamePool(par, outerThread);

        assertThat(inner.termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);
        assertThat(inner.termination().value()).isNotEqualTo(outerThread.get());
        assertThat(par.runtime().executorDependencyReport().cyclicComponents()).hasSize(1);
    }

    @Test
    void directHandoffAtTheMaximumWithAbortEndsTheInnerElementAsASubmissionFailure() {
        Par par = oneCoreWorker(1, new SynchronousQueue<>(), new ThreadPoolExecutor.AbortPolicy());

        ImmediateResult<String> inner = nestedOnSamePool(par, new AtomicReference<>());

        assertThat(inner.termination().kind()).isEqualTo(TaskTermination.Kind.FAILED);
        FailureCause cause = inner.termination().failureCause();
        assertThat(cause).isNotNull();
        assertThat(cause.kind()).isEqualTo(FailureCause.Kind.SUBMISSION_REJECTED);
        assertThat(par.runtime().executorDependencyReport().cyclicComponents()).hasSize(1);
    }

    @Test
    void directHandoffAtTheMaximumWithCallerRunsRunsTheInnerElementOnTheBlockedOuterWorker() {
        Par par = oneCoreWorker(1, new SynchronousQueue<>(), new ThreadPoolExecutor.CallerRunsPolicy());
        AtomicReference<@Nullable String> outerThread = new AtomicReference<>();

        ImmediateResult<String> inner = nestedOnSamePool(par, outerThread);

        assertThat(inner.termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);
        assertThat(outerThread.get()).isNotNull();
        assertThat(inner.termination().value()).isEqualTo(outerThread.get());
        assertThat(par.runtime().executorDependencyReport().cyclicComponents()).hasSize(1);
    }
}
