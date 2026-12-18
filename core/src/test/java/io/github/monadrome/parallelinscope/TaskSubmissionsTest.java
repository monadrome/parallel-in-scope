package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.google.common.util.concurrent.MoreExecutors;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class TaskSubmissionsTest {
    @Test
    void inlineExecutionRestoresTaskContextBeforeReturningToTheExecutor() throws Exception {
        TaskExecutionContext context = PreparedStates.singleTaskContext("inline");
        ExecutionPhaseHintFuture<String> future = TaskSubmissions.prepare(context, () -> {
            assertThat(TaskExecutionContext.current()).isSameAs(context);
            return "done";
        });
        TaskExecutionContext before = TaskExecutionContext.current();
        AtomicReference<TaskExecutionContext> afterRun = new AtomicReference<>(context);

        future.submitPrepared(command -> {
            command.run();
            afterRun.set(TaskExecutionContext.current());
        });

        assertThat(future.get(2, TimeUnit.SECONDS)).isEqualTo("done");
        assertThat(afterRun.get()).isSameAs(before);
        assertThat(TaskExecutionContext.current()).isSameAs(before);
    }

    @Test
    void aRejectionObservationSurvivesCancellationBetweenClaimAndSettlement() throws Exception {
        TaskExecutionContext context = PreparedStates.singleTaskContext("rejected");
        ExecutionPhaseHintFuture<String> future = TaskSubmissions.prepare(context, () -> "unreachable");
        Task<String> task = Task.of("rejected", context.multiTaskContext().cancellationToken(), future);
        RejectedExecutionException rejection = new RejectedExecutionException("full");

        // Settling a rejected sibling can trigger fail-fast cancellation after the batch claims all rejections.
        assertThat(future.claimSubmissionFailure(rejection)).isTrue();
        assertThat(future.cancel(true)).isTrue();
        future.settleSubmissionFailure();

        TaskExitObservation<String> exit = task.observationView().get(2, TimeUnit.SECONDS);
        TerminationAssertions.assertSubmissionFailure(task.termination());
        TerminationAssertions.assertSubmissionFailure(exit.termination());
        assertThat(exit.failure()).isSameAs(task.failure()).hasCause(rejection);
        assertThat(exit.startTimeNanos()).isZero();
        assertThat(exit.endTimeNanos()).isZero();
    }

    @Test
    void eachBatchElementGetsItsOwnCopyOfTheSubmittingContext() {
        TransmittableThreadLocal<List<Integer>> local = new TransmittableThreadLocal<List<Integer>>() {
            @Override
            public List<Integer> copy(List<Integer> value) {
                return new ArrayList<>(value);
            }
        };
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ParId id = ParId.of("worker");
        try (ParRuntime runtime = ParRuntime.builder().register(id, direct).build()) {
            local.set(new ArrayList<>(Collections.singletonList(0)));
            TaskBatchResult<Integer> result = runtime.par(id)
                    .map(
                            Arrays.asList(1, 2),
                            item -> {
                                List<Integer> copy = local.get();
                                copy.add(item);
                                return copy.size();
                            },
                            BatchOptions.timeout("copies", Duration.ofSeconds(30)));

            assertThat(result.valuesOrThrow()).containsExactly(2, 2);
            assertThat(local.get()).containsExactly(0);
        } finally {
            local.remove();
            direct.shutdownNow();
        }
    }

    @Test
    void replaySurroundsTheTaskAndRestoresTheWorkerBeforeFailureListeners() {
        List<String> events = new ArrayList<>();
        List<TaskExecutionContext> callbackContexts = new ArrayList<>();
        TransmittableThreadLocal<String> local = new TransmittableThreadLocal<String>() {
            @Override
            protected void beforeExecute() {
                events.add("before " + get());
                callbackContexts.add(TaskExecutionContext.current());
            }

            @Override
            protected void afterExecute() {
                events.add("after " + get());
                callbackContexts.add(TaskExecutionContext.current());
            }
        };
        TaskExecutionContext context = PreparedStates.singleTaskContext("relay");
        IllegalArgumentException failure = new IllegalArgumentException("user failure");
        try {
            local.set("captured");
            ExecutionPhaseHintFuture<String> future = TaskSubmissions.prepare(context, () -> {
                assertThat(TaskExecutionContext.current()).isSameAs(context);
                events.add("task " + local.get());
                local.set("changed");
                throw failure;
            });
            local.set("worker");
            future.addListener(() -> events.add("listener " + local.get()), MoreExecutors.directExecutor());

            future.run();

            assertThatThrownBy(future::get)
                    .isInstanceOf(ExecutionException.class)
                    .hasCause(failure);
            assertThat(callbackContexts).containsExactly(null, null);
            assertThat(events).containsExactly("before captured", "task captured", "after changed", "listener worker");
            assertThat(local.get()).isEqualTo("worker");
        } finally {
            local.remove();
        }
    }

    @Test
    void emptyCaptureHidesAndRestoresAWorkerOnlyValue() throws Exception {
        TransmittableThreadLocal<String> local = new TransmittableThreadLocal<>();
        Callable<String> wrapped = TaskSubmissions.wrapScoped(PreparedStates.singleTaskContext("relay"), local::get);
        local.set("worker");
        try {
            assertThat(wrapped.call()).isNull();
            assertThat(local.get()).isEqualTo("worker");
        } finally {
            local.remove();
        }
    }

    @Test
    void overlappingAndLaterCallsCannotReplayTheSnapshotAgain() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger replays = new AtomicInteger();
        TransmittableThreadLocal<String> local = new TransmittableThreadLocal<String>() {
            @Override
            protected void beforeExecute() {
                if (replays.incrementAndGet() == 1) {
                    started.countDown();
                    SettleSignallingExecutor.await(release);
                    // TTL catches hook failures, so make successful release visible to the test thread.
                    set("resumed " + get());
                }
            }
        };
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            local.set("captured");
            Callable<String> wrapped =
                    TaskSubmissions.wrapScoped(PreparedStates.singleTaskContext("relay"), local::get);
            local.remove();
            Future<String> first = worker.submit(wrapped);
            SettleSignallingExecutor.await(started);

            assertThatThrownBy(wrapped::call).isInstanceOf(IllegalStateException.class);
            assertThat(first.isDone()).isFalse();
            release.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo("resumed captured");
            assertThatThrownBy(wrapped::call).isInstanceOf(IllegalStateException.class);
            assertThat(replays).hasValue(1);
        } finally {
            local.remove();
            release.countDown();
            worker.shutdownNow();
        }
    }
}
