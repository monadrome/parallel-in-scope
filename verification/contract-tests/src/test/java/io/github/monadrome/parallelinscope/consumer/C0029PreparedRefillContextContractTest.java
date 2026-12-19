package io.github.monadrome.parallelinscope.consumer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskExitObservation;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Each handoff sees its own thread binding while every element sees an independent copy from before the first
 * handoff.
 */
@Tag("C-0029")
class C0029PreparedRefillContextContractTest extends ExecutionContextFixture {

    @Test
    void refillUsesPreparedCopiesAndRestoredWorker() throws Exception {
        BlockingQueue<Runnable> pending = new LinkedBlockingQueue<>();
        List<Thread> submitters = new CopyOnWriteArrayList<>();
        List<String> bindings = new CopyOnWriteArrayList<>();
        List<Integer> entered = new CopyOnWriteArrayList<>();
        ExecutorService queued = intercept(command -> {
            submitters.add(Thread.currentThread());
            bindings.add(context.get().toString());
            context.set(new StringBuilder("changed"));
            pending.add(command);
        });
        try (ParRuntime rt = runtime(queued, direct)) {
            Thread submitting = caller.submit(Thread::currentThread).get(WAIT, SECONDS);
            StringBuilder original = new StringBuilder("request");
            Future<TaskBatchResult<String>> outcome = caller.submit(() -> {
                context.set(original);
                return rt.defaultPar()
                        .map(
                                List.of(0, 1, 2, 3),
                                i -> {
                                    entered.add(i);
                                    return stamp(i);
                                },
                                options(2));
            });
            Runnable first = pending.poll(WAIT, SECONDS);
            Runnable second = pending.poll(WAIT, SECONDS);
            assertThat(first).isNotNull();
            assertThat(second).isNotNull();
            assertThat(outcome.isDone()).isFalse();
            assertThat(pending).isEmpty();
            context.set(new StringBuilder("worker"));
            second.run();
            for (int i = 0; i < 2; i++) {
                Runnable refill = pending.poll(WAIT, SECONDS);
                assertThat(refill).isNotNull();
                assertThat(pending).isEmpty();
                context.set(new StringBuilder("worker"));
                refill.run();
            }
            assertThat(outcome.isDone()).isFalse();
            first.run();
            successfulBatch(outcome.get(WAIT, SECONDS), "request0", "request1", "request2", "request3");
            assertThat(submitters).hasSize(4).startsWith(submitting, submitting);
            assertThat(bindings).hasSize(4).startsWith("request", "changed");
            for (int i = 2; i < 4; i++) {
                assertThat(submitters.get(i)).isIn(submitting, Thread.currentThread());
                assertThat(bindings.get(i)).isEqualTo(submitters.get(i) == submitting ? "changed" : "worker");
            }
            assertThat(entered).containsExactlyInAnyOrder(0, 1, 2, 3);
            assertThat(original.toString()).isEqualTo("request");
            assertThat(pending).isEmpty();
        }
    }
}

/** Shared public-API fixture with fresh executors and a copying thread local per test. */
abstract class ExecutionContextFixture {
    static final Duration BUDGET = Duration.ofMinutes(2);
    static final int WAIT = 15;
    static final ParId WORK = ParId.of("work");
    static final ParId INLINE = ParId.of("inline");
    static final ParId OTHER = ParId.of("other");

    final ExecutorService worker = pool(1);
    final ExecutorService caller = pool(1);
    final ExecutorService direct = MoreExecutors.newDirectExecutorService();
    final TransmittableThreadLocal<StringBuilder> context = new TransmittableThreadLocal<StringBuilder>() {
        @Override
        public StringBuilder copy(StringBuilder value) {
            return new StringBuilder(value);
        }
    };

    static ExecutorService pool(int size) {
        return Executors.newFixedThreadPool(size, run -> new Thread(null, run, "contract-worker", 0, false));
    }

    @AfterEach
    void cleanUp() throws InterruptedException {
        context.remove();
        worker.shutdownNow();
        caller.shutdownNow();
        direct.shutdownNow();
        assertThat(worker.awaitTermination(WAIT, SECONDS)).isTrue();
        assertThat(caller.awaitTermination(WAIT, SECONDS)).isTrue();
    }

    ExecutorService intercept(Executor handoff) {
        return new ForwardingExecutorService() {
            @Override
            protected ExecutorService delegate() {
                return direct;
            }

            @Override
            public void execute(Runnable command) {
                handoff.execute(command);
            }
        };
    }

    ParRuntime runtime(ExecutorService work, ExecutorService other) {
        return ParRuntime.builder()
                .register(WORK, work)
                .register(INLINE, direct)
                .register(OTHER, other)
                .defaultPar(WORK)
                .build();
    }

    static BatchOptions options(int width) {
        return BatchOptions.timeout("batch", BUDGET).parallelism(width).closeGrace(Duration.ofSeconds(WAIT));
    }

    String stamp(int index) {
        return context.get().append(index).toString();
    }

    static void await(CountDownLatch gate, String description) {
        assertThat(Uninterruptibles.awaitUninterruptibly(gate, WAIT, SECONDS))
                .as(description)
                .isTrue();
    }

    static void userFailure(ImmediateResult<?> result, TaskExitObservation<?> exit, Throwable original) {
        assertThat(result.termination().kind()).isEqualTo(TaskTermination.Kind.FAILED);
        assertThat(result.failureCause().kind()).isEqualTo(FailureCause.Kind.USER_CODE_FAILURE);
        assertThat(result.failureCause().cause()).isSameAs(original);
        assertThat(result.throwable()).isSameAs(original);
        assertThat(exit.termination().kind()).isEqualTo(TaskTermination.Kind.FAILED);
        assertThat(exit.termination().failureCause().kind()).isEqualTo(FailureCause.Kind.USER_CODE_FAILURE);
        assertThat(exit.failure()).isSameAs(original);
    }

    static void rejected(ImmediateResult<?> result, Throwable original) {
        assertThat(result.termination().kind()).isEqualTo(TaskTermination.Kind.FAILED);
        assertThat(result.failureCause().kind()).isEqualTo(FailureCause.Kind.SUBMISSION_REJECTED);
        Throwable cause = result.failureCause().cause();
        while (cause != null && cause != original) {
            cause = cause.getCause();
        }
        assertThat(cause).isSameAs(original);
    }

    static void cancelled(ImmediateResult<?> result, CancellationReason.Kind reason) {
        assertThat(result.termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
        assertThat(result.cancellationReason().kind()).isEqualTo(reason);
    }

    static void neverStarted(TaskExitObservation<?> exit) {
        assertThat(exit.startTimeNanos()).isZero();
        assertThat(exit.endTimeNanos()).isZero();
        assertThat(exit.waitTime()).isEqualTo(Duration.ZERO);
        assertThat(exit.executionTime()).isEqualTo(Duration.ZERO);
        assertThat(exit.totalTime()).isEqualTo(Duration.ZERO);
    }

    static void successfulBatch(TaskBatchResult<String> result, String... values) {
        assertThat(result.valuesOrThrow()).containsExactly(values);
        assertThat(result.executionExitConfirmed()).isTrue();
        assertThat(result.unexitedExecutions()).isEmpty();
        assertThat(result.results()).hasSize(values.length);
        assertThat(result.completions()).hasSize(values.length);
        for (int i = 0; i < values.length; i++) {
            TaskExitObservation<String> exit = result.completions().get(i);
            assertThat(exit.taskIndex()).isEqualTo(i);
            assertThat(exit.taskName()).isEqualTo("batch");
            assertThat(exit.successful()).isTrue();
            assertThat(exit.termination().kind())
                    .isEqualTo(result.results().get(i).termination().kind());
            assertThat(exit.result()).isEqualTo(values[i]);
            assertThat(exit.termination().value()).isEqualTo(values[i]);
        }
    }

    static final class HeldExit {
        final SettableFuture<Void> signal = SettableFuture.create();
        final CountDownLatch inFinally = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        int run() {
            try {
                return 1;
            } finally {
                inFinally.countDown();
                await(release, "allow finally to exit");
            }
        }

        void cancel() {
            await(inFinally, "task reached finally");
            signal.set(null);
        }
    }
}
