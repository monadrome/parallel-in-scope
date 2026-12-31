package io.github.monadrome.parallelinscope;

import static java.util.Collections.singleton;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("C-0010")
class C0010EnclosingCancellationWakesNestedAdapterContractTest {
    private ExecutorService executor;
    private ParRuntime runtime;
    private Par par;

    @BeforeEach
    void createRuntime() {
        executor = Executors.newFixedThreadPool(6);
        runtime = ParRuntime.builder().register(ParId.of("contract"), executor).build();
        par = runtime.par(ParId.of("contract"));
    }

    @AfterEach
    void closeRuntimeAndExecutor() {
        try {
            if (runtime != null) {
                runtime.close();
            }
        } finally {
            if (executor != null) {
                executor.shutdownNow();
            }
        }
    }

    private enum ParentExit {
        CHECKPOINT,
        RETURN_AFTER_INTERRUPT
    }

    @ParameterizedTest
    @EnumSource(ParentExit.class)
    @Timeout(60)
    void enclosingCancellationWakesNestedAdapter(ParentExit parentExit) throws Exception {
        CountDownLatch adapterEntered = new CountDownLatch(1);
        AtomicReference<Thread> adapterThread = new AtomicReference<>();
        SignallingLatch blocker = new SignallingLatch(adapterEntered, adapterThread);
        AtomicLong cancellationTriggeredNanos = new AtomicLong();
        AtomicBoolean cancellationTriggered = new AtomicBoolean();
        AtomicReference<TaskBatchResult<Object>> nestedResult = new AtomicReference<>();
        AtomicReference<Throwable> nestedThrown = new AtomicReference<>();
        CountDownLatch releaseParent = new CountDownLatch(1);
        AtomicReference<Throwable> parentAcknowledgement = new AtomicReference<>();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        Future<TaskBatchResult<Object>> call =
                caller.submit(() -> par.batch(options("outer-failure", Duration.ofSeconds(30)))
                        .map(Arrays.asList(0, 1), index -> {
                            if (index == 0) {
                                TaskBatchResult<Object> nested = par.batch(BatchOptions.inheritTimeout("nested")
                                                .closeGrace(Duration.ofSeconds(5)))
                                        .map(singleton(1), ignored -> {
                                            try {
                                                Checkpoints.checkAwait(blocker, Duration.ofSeconds(20));
                                                return null;
                                            } catch (RuntimeException exception) {
                                                nestedThrown.set(exception);
                                                throw exception;
                                            }
                                        })
                                        .runAll();
                                nestedResult.set(nested);
                                if (parentExit == ParentExit.RETURN_AFTER_INTERRUPT) {
                                    // Only future cancellation can wake this plain wait. Return
                                    // normally to catch a missing drain even after token commit.
                                    parentAcknowledgement.set(awaitOrReportInterruption(releaseParent));
                                    return null;
                                }
                                // The nested wait can wake before cancellation reaches this future.
                                // A normal return could win that race and legitimately succeed.
                                try {
                                    Checkpoints.checkpoint();
                                    return null;
                                } catch (RuntimeException acknowledgement) {
                                    parentAcknowledgement.set(acknowledgement);
                                    throw acknowledgement;
                                }
                            }
                            await(adapterEntered);
                            awaitWaiting(adapterThread);
                            cancellationTriggeredNanos.set(System.nanoTime());
                            cancellationTriggered.set(true);
                            throw new IllegalStateException("outer failure");
                        })
                        .runAll());
        TaskBatchResult<Object> outer;
        try {
            await(adapterEntered);
            outer = call.get(2, SECONDS);
        } finally {
            releaseParent.countDown();
            blocker.countDown();
            caller.shutdownNow();
            assertThat(caller.awaitTermination(10, SECONDS))
                    .as("caller executor termination")
                    .isTrue();
        }
        assertThat(cancellationTriggered.get())
                .as("enclosing cancellation trigger")
                .isTrue();
        assertThat(System.nanoTime() - cancellationTriggeredNanos.get())
                .as("completion after enclosing cancellation")
                .isLessThan(SECONDS.toNanos(2));
        assertThat(nestedThrown.get()).isInstanceOf(LeanCancellationException.class);
        if (parentExit == ParentExit.RETURN_AFTER_INTERRUPT) {
            assertThat(parentAcknowledgement.get()).isInstanceOf(InterruptedException.class);
        } else {
            assertThat(parentAcknowledgement.get()).isInstanceOf(LeanCancellationException.class);
        }
        assertCancelled(nestedResult.get().results().get(0), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        assertCancelled(outer.results().get(0), CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
    }

    private static BatchOptions options(String name, Duration timeout) {
        return BatchOptions.timeout(name, timeout).closeGrace(Duration.ofSeconds(5));
    }

    private static void await(CountDownLatch latch) {
        InterruptedException interruption = awaitOrReportInterruption(latch);
        if (interruption != null) {
            throw new AssertionError(interruption);
        }
    }

    private static InterruptedException awaitOrReportInterruption(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, SECONDS)).as("coordination latch").isTrue();
            return null;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return exception;
        }
    }

    private static void awaitWaiting(AtomicReference<Thread> threadReference) {
        long limit = System.nanoTime() + SECONDS.toNanos(10);
        Thread thread = threadReference.get();
        while (thread != null && thread.getState() != Thread.State.TIMED_WAITING && System.nanoTime() - limit < 0) {
            Thread.yield();
        }
        assertThat(thread).isNotNull();
        assertThat(thread.getState()).as("adapter thread state").isEqualTo(Thread.State.TIMED_WAITING);
    }

    private static void assertCancelled(ImmediateResult<?> result, CancellationReason.Kind reason) {
        assertThat(result.termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
        assertThat(result.cancellationReason()).isNotNull();
        assertThat(result.cancellationReason().kind()).isEqualTo(reason);
    }

    private static final class SignallingLatch extends CountDownLatch {
        private final CountDownLatch entered;
        private final AtomicReference<Thread> waitingThread;

        private SignallingLatch(CountDownLatch entered, AtomicReference<Thread> waitingThread) {
            super(1);
            this.entered = entered;
            this.waitingThread = waitingThread;
        }

        @Override
        public boolean await(long timeout, TimeUnit unit) throws InterruptedException {
            waitingThread.set(Thread.currentThread());
            entered.countDown();
            return super.await(timeout, unit);
        }
    }
}
