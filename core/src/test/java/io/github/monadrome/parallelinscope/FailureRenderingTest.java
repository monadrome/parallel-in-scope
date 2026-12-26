package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.internal.InternalFutureFailureAccess;
import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** A broken diagnostic must never prevent a scope from recording a task failure. */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class FailureRenderingTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    private static final TaskKey<Integer> PRICE = TaskKey.named("price");
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final ParRuntime runtime =
            ParRuntime.builder().register(ParId.of("io"), executor).build();
    private final Par par = runtime.par(ParId.of("io"));
    private final RuntimeException failure = new RuntimeException("original") {
        @Override
        public String toString() {
            throw new IllegalStateException("cannot render");
        }
    };

    @AfterEach
    void tearDown() throws InterruptedException {
        runtime.close();
        executor.shutdownNow();
        assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }

    private TaskBatchResult<Integer> failedBatch(RuntimeException problem) {
        return par.batch("prices", TIMEOUT)
                .<Integer, Integer>map(Collections.singletonList(1), value -> {
                    throw problem;
                })
                .runAll();
    }

    @Test
    void bothFutureReadsPreserveTheCause() throws Exception {
        ExecutionPhaseHintFuture<Integer> future = ExecutionPhaseHintFuture.create(() -> {
            throw failure;
        });
        future.run();
        assertThatThrownBy(future::get).isInstanceOf(ExecutionException.class).hasCauseReference(failure);
        assertThatThrownBy(() -> future.get(1, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseReference(failure);
        ExecutionPhaseHintFuture<Integer> success = ExecutionPhaseHintFuture.create(() -> 17);
        success.run();
        assertThat(success.get(1, TimeUnit.SECONDS)).isEqualTo(17);
    }

    @Test
    void timeoutDiagnosticStillIdentifiesThePendingTaskAndPhase() {
        ExecutionPhaseHintFuture<Integer> task =
                ExecutionPhaseHintFuture.create(() -> 42, PreparedStates.trackedSlot("pricing"));

        assertThatThrownBy(() -> task.get(0, TimeUnit.NANOSECONDS))
                .isInstanceOf(TimeoutException.class)
                .hasMessageContaining("pricing")
                .hasMessageContaining("phase=SUBMITTED");
        assertThat(task.cancel(false)).isTrue();
    }

    @Test
    void settlingWhileFormattingATimeoutDoesNotRenderTheCause() {
        FailurePreservingFuture<Integer> future = new FailurePreservingFuture<Integer>() {
            @Override
            protected String pendingToString() {
                // Force completion between the pending check and the diagnostic's final state read.
                setException(failure);
                return "pending";
            }
        };
        assertThatThrownBy(() -> future.get(0, TimeUnit.NANOSECONDS)).isInstanceOf(TimeoutException.class);
        // Formatting the timeout itself must have reached the gate before this diagnostic read.
        assertThat(future.isDone()).isTrue();
        assertThat(future.toString())
                .contains("status=FAILURE", failure.getClass().getName())
                .doesNotContain("pending");
    }

    @Test
    void failFastDoesNotRenderAnErrorOnTheWorker() throws Exception {
        CountDownLatch rendered = new CountDownLatch(1);
        AssertionError original = new AssertionError("original") {
            @Override
            public String toString() {
                rendered.countDown();
                throw new AssertionError("cannot render");
            }
        };
        BatchCombinedResult<Integer, Integer> batch = par.batch("prices", TIMEOUT)
                .joinPolicy(JoinPolicy.FAIL_FAST)
                .<Integer, Integer>map(Collections.singletonList(1), value -> {
                    throw original;
                })
                .combine(par, values -> 42)
                .runAll();
        assertThatThrownBy(batch::terminalValueOrThrow).isSameAs(original);
        // A second job on the single worker runs only after completion listeners finish.
        executor.submit(() -> {}).get(2, TimeUnit.SECONDS);
        assertThat(rendered.getCount()).isOne();
    }

    @Test
    void failedElementCannotStrandTheCombineDuringDeadlineCancellation() {
        AssertionError original = new AssertionError("original") {
            @Override
            public String toString() {
                throw new AssertionError("cannot render");
            }
        };
        CountDownLatch pending = new CountDownLatch(1);
        BatchCombinedResult<Integer, Integer> batch = par.batch("prices", TIMEOUT)
                .joinPolicy(JoinPolicy.AWAIT_ALL)
                .map(Arrays.asList(1, 2), value -> {
                    if (value == 1) {
                        throw original;
                    }
                    Checkpoints.checkAwait(pending);
                    return value;
                })
                .combine(par, values -> 42)
                .runAll();
        assertThatThrownBy(batch::terminalValueOrThrow).isSameAs(original);
        assertThat(batch.terminalResult().termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
    }

    @Test
    void combineFailureIsPreserved() {
        BatchCombinedResult<Integer, Integer> batch = par.batch("prices", TIMEOUT)
                .map(Collections.singletonList(1), value -> value)
                .<Integer>combine(par, values -> {
                    throw failure;
                })
                .runAll();
        assertThatThrownBy(batch::terminalValueOrThrow).isSameAs(failure);
        TaskGroupResult<Integer> group = runtime.group("prices", TIMEOUT)
                .par(PRICE, par, () -> 1)
                .combineValues(TaskKey.<Integer>named("quote"), par, values -> {
                    throw failure;
                })
                .runAll();
        assertThatThrownBy(group::terminalValueOrThrow).isSameAs(failure);
    }

    @Test
    void batchPreservesFailure() {
        TaskBatchResult<Integer> batch = failedBatch(failure);
        assertThat(batch.results().get(0).throwable()).isSameAs(failure);
        assertThat(batch.completions().get(0).failure()).isSameAs(failure);
        assertThatThrownBy(batch::valuesOrThrow).isSameAs(failure);
    }

    @Test
    void groupFinishesWithOriginalFailure() {
        TaskGroupResult<?> group = runtime.group("prices", TIMEOUT)
                .par(PRICE, par, () -> {
                    throw failure;
                })
                .runAll();
        assertThat(group.resultOf(PRICE).throwable()).isSameAs(failure);
        assertThat(java.util.Objects.requireNonNull(group.members().get("price"))
                        .failure())
                .isSameAs(failure);
        assertThatThrownBy(group::orThrow).isSameAs(failure);
    }

    @Test
    void adoptedFailureIsPreserved() {
        SettableFuture<Integer> source = SettableFuture.create();
        source.setException(failure);
        TaskGroupResult<?> group =
                runtime.group("prices", TIMEOUT).adopt(PRICE, source).runAll();
        assertThat(group.resultOf(PRICE).throwable()).isSameAs(failure);
    }

    @Test
    void cancelledSourceNeedsNoRead() {
        SimpleForwardingListenableFuture<Integer> source =
                new SimpleForwardingListenableFuture<Integer>(Futures.immediateCancelledFuture()) {
                    @Override
                    public Integer get() {
                        throw new AssertionError("cancelled source was read");
                    }
                };
        TaskGroupResult<?> result =
                runtime.group("prices", TIMEOUT).adopt(PRICE, source).runAll();
        assertThat(result.resultOf(PRICE).termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
    }

    @Test
    void opaqueSourceExposesOnlyItsReadError() {
        SimpleForwardingListenableFuture<Integer> source =
                new SimpleForwardingListenableFuture<Integer>(Futures.immediateFailedFuture(failure)) {
                    @Override
                    public Integer get() {
                        throw failure;
                    }
                };
        TaskGroupResult<?> result =
                runtime.group("prices", TIMEOUT).adopt(PRICE, source).runAll();
        assertThat(result.resultOf(PRICE).throwable()).isSameAs(failure);
    }

    @Test
    void adoptedFailureAccessorCannotStrandTheMirror() {
        TaskGroupResult<?> result = runtime.group("prices", TIMEOUT)
                .adopt(PRICE, new BrokenFailureAccess(failure))
                .runAll();
        assertThat(result.resultOf(PRICE).throwable()).isSameAs(failure);
    }

    @Test
    void checkedFailureFromAnAdoptedAccessorIsPreserved() {
        IOException checked = new IOException("read failed");
        TaskGroupResult<?> result = runtime.group("prices", TIMEOUT)
                .adopt(PRICE, new BrokenFailureAccess(checked))
                .runAll();
        assertThat(result.resultOf(PRICE).throwable()).isSameAs(checked);
    }

    @Test
    void foreignFailureAccessorIsNeverCalled() throws Exception {
        CountDownLatch called = new CountDownLatch(1);
        ListenableFuture<Integer> source = new BrokenFailureAccess(failure) {
            @Override
            protected Throwable tryInternalFastPathGetFailure() {
                called.countDown();
                return super.tryInternalFastPathGetFailure();
            }

            @Override
            public Integer get() {
                return 17;
            }
        };
        assertThat(runtime.group("prices", TIMEOUT)
                        .adopt(PRICE, source)
                        .runAll()
                        .valuesOrThrow()
                        .valueOf(PRICE))
                .isEqualTo(17);
        assertThat(called.getCount()).isOne();
    }

    /** A foreign source with a broken optional accessor and an independent ordinary read. */
    private static class BrokenFailureAccess extends InternalFutureFailureAccess implements ListenableFuture<Integer> {
        private final Throwable problem;

        BrokenFailureAccess(Throwable problem) {
            this.problem = problem;
        }

        @Override
        protected Throwable tryInternalFastPathGetFailure() {
            return throwUnchecked(problem);
        }

        // A non-Java source can throw a checked exception through a method with no throws clause.
        @SuppressWarnings("unchecked")
        private static <V, E extends Throwable> V throwUnchecked(Throwable problem) throws E {
            throw (E) problem;
        }

        @Override
        public boolean isDone() {
            return true;
        }

        @Override
        public boolean isCancelled() {
            return false;
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            return false;
        }

        @Override
        public void addListener(Runnable listener, Executor executor) {
            executor.execute(listener);
        }

        @Override
        public Integer get() {
            return throwUnchecked(problem);
        }

        @Override
        public Integer get(long timeout, TimeUnit unit) {
            return get();
        }
    }

    @Test
    void adoptedReadKeepsTheWrapperWhenItsCauseCannotBeRead() {
        ExecutionException original = new ExecutionException("cannot read", null) {
            @Override
            public Throwable getCause() {
                throw new IllegalStateException("no cause");
            }
        };
        assertAdoptedWrapper(original);
    }

    @Test
    void adoptedReadPreservesAnExecutionExceptionWithoutACause() {
        assertAdoptedWrapper(new ExecutionException("missing cause", null));
    }

    private void assertAdoptedWrapper(ExecutionException original) {
        SimpleForwardingListenableFuture<Integer> source =
                new SimpleForwardingListenableFuture<Integer>(Futures.immediateFailedFuture(original)) {
                    @Override
                    public Integer get() throws ExecutionException {
                        throw original;
                    }
                };
        TaskGroupResult<?> result =
                runtime.group("prices", TIMEOUT).adopt(PRICE, source).runAll();
        assertThat(result.resultOf(PRICE).throwable()).isSameAs(original);
    }

    @Test
    void reportFallsBackToClassName() {
        RuntimeException unreadable = new RuntimeException() {
            @Override
            public String getMessage() {
                throw new IllegalStateException("no message");
            }

            @Override
            public String toString() {
                return "safe";
            }
        };
        assertThat(failedBatch(unreadable).reportString())
                .isEqualTo("FAILED:1 | firstException=" + unreadable.getClass().getName());
    }

    @Test
    void reportingPreservesAnExistingInterruptEvenWhenTheMessageConsumesIt() {
        RuntimeException unreadable = new RuntimeException() {
            @Override
            public String getMessage() {
                if (Thread.interrupted()) {
                    throw new IllegalStateException("interrupted");
                }
                return "message";
            }
        };
        Thread.currentThread().interrupt();
        try {
            String message = TaskBatchResult.reportMessage(unreadable);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(message).isEqualTo(unreadable.getClass().getName());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void successfulMessageReadCannotConsumeAnExistingInterrupt() {
        RuntimeException readable = new RuntimeException() {
            @Override
            public String getMessage() {
                Thread.interrupted();
                return "message";
            }
        };
        Thread.currentThread().interrupt();
        try {
            String message = TaskBatchResult.reportMessage(readable);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(message).isEqualTo("message");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void interruptedMessageReadRestoresTheSignal() {
        RuntimeException unreadable = new RuntimeException() {
            @Override
            public String getMessage() {
                return BrokenFailureAccess.throwUnchecked(new InterruptedException());
            }
        };
        try {
            String message = TaskBatchResult.reportMessage(unreadable);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(message).isEqualTo(unreadable.getClass().getName());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void interruptedCauseReadRestoresTheSignal() {
        ExecutionException original = new ExecutionException("unreadable", null) {
            @Override
            public Throwable getCause() {
                return BrokenFailureAccess.throwUnchecked(new InterruptedException());
            }
        };
        try {
            assertAdoptedWrapper(original);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void reportStaysOnOneLine() {
        assertThat(failedBatch(new RuntimeException("a\r\nb\nc\rd")).reportString())
                .isEqualTo("FAILED:1 | firstException=a b c d");
    }
}
