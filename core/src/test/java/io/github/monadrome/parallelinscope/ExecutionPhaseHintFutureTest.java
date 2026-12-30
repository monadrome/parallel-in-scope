package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.withSettings;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.Uninterruptibles;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests the {@link ExecutionPhaseHintFuture} phase machine and the submission wiring {@link
 * SlidingWindowSubmitter} uses: a completion-queue listener registered before the executor
 * handoff.
 */
public class ExecutionPhaseHintFutureTest {

    @Test
    public void cancellationDeliveryCannotReachTheNextTask() throws Exception {
        CountDownLatch executionEntered = new CountDownLatch(1);
        CountDownLatch executionRelease = new CountDownLatch(1);
        CountDownLatch deliveryEntered = new CountDownLatch(1);
        CountDownLatch deliveryRelease = new CountDownLatch(1);
        CountDownLatch nextEntered = new CountDownLatch(1);
        CountDownLatch nextRelease = new CountDownLatch(1);
        AtomicBoolean nextInterrupted = new AtomicBoolean();
        ExecutionPhaseHintFuture<Void> future = ExecutionPhaseHintFuture.create(() -> {
            executionEntered.countDown();
            executionRelease.await();
            return null;
        });
        Thread worker =
                new Thread(() -> {
                    future.run();
                    // A pool clears the old task's flag before starting its next task.
                    Thread.interrupted();
                    nextEntered.countDown();
                    try {
                        nextRelease.await();
                    } catch (InterruptedException e) {
                        nextInterrupted.set(true);
                        Thread.currentThread().interrupt();
                    }
                }) {
                    @Override
                    public void interrupt() {
                        deliveryEntered.countDown();
                        awaitUninterruptibly(deliveryRelease);
                        super.interrupt();
                    }
                };
        Thread canceller = new Thread(() -> future.cancel(true));
        worker.setDaemon(true);
        canceller.setDaemon(true);
        try {
            worker.start();
            assertThat(executionEntered.await(5, TimeUnit.SECONDS)).isTrue();
            canceller.start();
            assertThat(deliveryEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(future.phase()).isEqualTo(ExecutionPhase.CANCEL_REQUESTED_RUNNING);
            executionRelease.countDown();
            long cleanupDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!future.callableReleased() && System.nanoTime() < cleanupDeadline) {
                Thread.sleep(1L);
            }
            assertThat(future.callableReleased()).as("A reached runner cleanup").isTrue();
            // The delivery is still held. Waiting for it must give up the CPU even after the task exits.
            await().atMost(2, TimeUnit.SECONDS).until(() -> {
                Thread.State state = worker.getState();
                return state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING;
            });
            assertThat(nextEntered.await(200, TimeUnit.MILLISECONDS))
                    .as("worker must not start another task while delivery is pending")
                    .isFalse();
            deliveryRelease.countDown();
            canceller.join(5000);
            assertThat(canceller.isAlive()).isFalse();
            assertThat(nextEntered.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            executionRelease.countDown();
            deliveryRelease.countDown();
            canceller.join(5000);
            nextRelease.countDown();
            worker.join(5000);
        }
        assertThat(worker.isAlive()).isFalse();
        assertThat(nextInterrupted).isFalse();
        assertThat(future.phase()).isEqualTo(ExecutionPhase.TERMINAL);
    }

    /**
     * An executor handoff {@code Error} rejects the future before its diagnostic is logged, so a
     * logging backend that blocks cannot hold the future pending.
     */
    @Test
    public void aBlockedLogBackendDoesNotHoldAHandoffErrorUnsettled() throws Exception {
        java.util.logging.Logger logger = java.util.logging.Logger.getLogger(ExecutionPhaseHintFuture.class.getName());
        CountDownLatch logging = new CountDownLatch(1);
        CountDownLatch releaseLogging = new CountDownLatch(1);
        java.util.logging.Handler blocking = new java.util.logging.Handler() {
            @Override
            public void publish(java.util.logging.LogRecord record) {
                if (record.getMessage() != null && record.getMessage().contains("executor handoff threw an Error")) {
                    logging.countDown();
                    Uninterruptibles.awaitUninterruptibly(releaseLogging);
                }
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        logger.addHandler(blocking);
        ExecutionPhaseHintFuture<Integer> future = ExecutionPhaseHintFuture.create(() -> 1);
        Thread submitting = new Thread(() -> future.submitPrepared(command -> {
            throw new AssertionError("handoff broken");
        }));
        submitting.setDaemon(true);
        try {
            submitting.start();
            assertThat(logging.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(future.isDone())
                    .as("the future settles while the diagnostic is still being logged")
                    .isTrue();
        } finally {
            releaseLogging.countDown();
            logger.removeHandler(blocking);
            submitting.join(5000);
        }
        assertThat(submitting.isAlive()).isFalse();
    }

    /**
     * A custom {@code interrupt()} that, after delivering, waits until the runner has released its
     * callable must not deadlock with a task that fails after the interrupt: the runner's cleanup
     * precedes its wait for the delivery, and the late failure is classified only after both.
     */
    @Test
    public void anInterruptThatWaitsForRunnerCleanupDoesNotDeadlockALateFailure() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        AtomicReference<ExecutionPhaseHintFuture<Void>> holder = new AtomicReference<>();
        AtomicBoolean cleanupSeen = new AtomicBoolean();
        ExecutionPhaseHintFuture<Void> future = ExecutionPhaseHintFuture.create(() -> {
            entered.countDown();
            new CountDownLatch(1).await();
            return null;
        });
        holder.set(future);
        Thread worker = new Thread(future) {
            @Override
            public void interrupt() {
                super.interrupt();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!verifyNotNull(holder.get()).callableReleased() && System.nanoTime() < deadline) {
                    Thread.yield();
                }
                cleanupSeen.set(verifyNotNull(holder.get()).callableReleased());
            }
        };
        worker.setDaemon(true);
        Thread canceller = new Thread(() -> future.cancel(true));
        canceller.setDaemon(true);
        worker.start();
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        canceller.start();
        canceller.join(10_000);
        worker.join(10_000);
        assertThat(canceller.isAlive()).isFalse();
        assertThat(worker.isAlive()).isFalse();
        assertThat(cleanupSeen)
                .as("the runner released its callable while delivery was open")
                .isTrue();
        assertThat(future.phase()).isEqualTo(ExecutionPhase.TERMINAL);
    }

    /**
     * A completion listener that throws out of the handoff rejection must not suppress the
     * handoff {@code Error}'s diagnostic.
     */
    @Test
    public void aThrowingSettlementStillLogsTheHandoffError() throws Exception {
        java.util.logging.Logger logger = java.util.logging.Logger.getLogger(ExecutionPhaseHintFuture.class.getName());
        java.util.List<java.util.logging.LogRecord> records =
                java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        java.util.logging.Handler capture = new java.util.logging.Handler() {
            @Override
            public void publish(java.util.logging.LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        logger.addHandler(capture);
        try {
            ExecutionPhaseHintFuture<Integer> future = ExecutionPhaseHintFuture.create(() -> 1);
            future.addListener(
                    () -> {
                        throw new AssertionError("listener broken");
                    },
                    MoreExecutors.directExecutor());
            AssertionError handoff = new AssertionError("handoff broken");
            try {
                future.submitPrepared(command -> {
                    throw handoff;
                });
            } catch (Throwable listenerFailure) {
                // A throwing direct listener may escape the settlement; the diagnostic must not.
            }
            assertThat(future.isDone()).isTrue();
            assertThat(records).anySatisfy(record -> {
                assertThat(record.getLevel()).isEqualTo(java.util.logging.Level.SEVERE);
                assertThat(record.getThrown()).isSameAs(handoff);
            });
        } finally {
            logger.removeHandler(capture);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void failedInterruptDeliveryDoesNotStrandTheRunner(boolean checked) throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutionPhaseHintFuture<Void> future = ExecutionPhaseHintFuture.create(() -> {
            entered.countDown();
            release.await();
            return null;
        });
        AtomicInteger notifications = new AtomicInteger();
        AtomicReference<Boolean> repeated = new AtomicReference<>();
        future.addListener(
                () -> {
                    notifications.incrementAndGet();
                    repeated.set(future.cancel(true));
                },
                Runnable::run);
        Throwable denied = checked ? new IOException("checked refusal") : new SecurityException("interrupt denied");
        Thread worker = new Thread(future) {
            @Override
            public void interrupt() {
                PreparedStates.throwUnchecked(denied);
            }
        };
        worker.setDaemon(true);
        try {
            worker.start();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> future.cancel(true)).isSameAs(denied);
            assertThat(notifications).hasValue(1);
            assertThat(repeated).hasValue(false);
            assertThat(future.phase()).isEqualTo(ExecutionPhase.CANCEL_REQUESTED_RUNNING);
        } finally {
            release.countDown();
            worker.join(5000);
        }
        assertThat(worker.isAlive()).isFalse();
    }

    @Test
    public void selfCancellationRestoresTheBorrowedThreadsEntryFlag() throws Exception {
        AtomicReference<ExecutionPhaseHintFuture<Void>> holder = new AtomicReference<>();
        AtomicBoolean cleanExecutionEntry = new AtomicBoolean();
        AtomicBoolean entryRestored = new AtomicBoolean();
        ExecutionPhaseHintFuture<Void> future = ExecutionPhaseHintFuture.create(() -> {
            cleanExecutionEntry.set(!Thread.currentThread().isInterrupted());
            verifyNotNull(holder.get()).cancel(true);
            return null;
        });
        holder.set(future);
        Thread borrowed = new Thread(() -> {
            Thread.currentThread().interrupt();
            future.run();
            entryRestored.set(Thread.currentThread().isInterrupted());
        });
        borrowed.setDaemon(true);
        borrowed.start();
        borrowed.join(5000);
        assertThat(borrowed.isAlive()).isFalse();
        assertThat(cleanExecutionEntry).isTrue();
        assertThat(entryRestored).isTrue();
        assertThat(future.isCancelled()).isTrue();
    }

    @Test
    public void failedEntryFlagRestorationStillPublishesTerminal() throws Exception {
        ExecutionPhaseHintFuture<Integer> future = ExecutionPhaseHintFuture.create(() -> 1);
        AtomicInteger interrupts = new AtomicInteger();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread borrowed =
                new Thread(() -> {
                    Thread.currentThread().interrupt();
                    try {
                        future.run();
                    } catch (SecurityException denied) {
                        failure.set(denied);
                    }
                }) {
                    @Override
                    public void interrupt() {
                        if (interrupts.incrementAndGet() > 1) {
                            throw new SecurityException("restore denied");
                        }
                        super.interrupt();
                    }
                };
        borrowed.setDaemon(true);
        borrowed.start();
        borrowed.join(5000);
        assertThat(borrowed.isAlive()).isFalse();
        assertThat(failure.get()).isInstanceOf(SecurityException.class);
        assertThat(future.isDone()).isTrue();
        assertThat(future.get()).isEqualTo(1);
        assertThat(future.phase()).isEqualTo(ExecutionPhase.TERMINAL);
    }

    private static <V> ExecutionPhaseHintFuture<V> submit(
            Executor executor, BlockingQueue<ListenableFuture<V>> completions, Callable<V> taskCode) {
        ExecutionPhaseHintFuture<V> future = ExecutionPhaseHintFuture.create(taskCode);
        future.addListener(() -> completions.add(future), MoreExecutors.directExecutor());
        executor.execute(future);
        return future;
    }

    @Test
    public void phaseQueryReportsPreparationCompletionAndCancellation() throws Exception {
        ExecutionPhaseHintFuture<Integer> completed = ExecutionPhaseHintFuture.create(() -> 1);
        assertThat(completed.phase()).isEqualTo(ExecutionPhase.SUBMITTED);
        completed.run();
        assertThat(completed.get()).isEqualTo(1);
        assertThat(completed.phase()).isEqualTo(ExecutionPhase.TERMINAL);

        AtomicInteger calls = new AtomicInteger();
        ExecutionPhaseHintFuture<Integer> cancelled = ExecutionPhaseHintFuture.create(calls::incrementAndGet);
        assertThat(cancelled.cancel(false)).isTrue();
        cancelled.run();
        assertThat(cancelled.phase()).isEqualTo(ExecutionPhase.CANCELLED_BEFORE_RUN);
        assertThat(cancelled.callableReleased()).isTrue();
        assertThat(calls).hasValue(0);
    }

    @Test
    public void queuedCancellationWithInterruptDoesNotEnterBodyWhenDequeuedLater() throws Exception {
        ThreadPoolExecutor executor =
                new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        CountDownLatch blockerEntered = new CountDownLatch(1);
        CountDownLatch blockerRelease = new CountDownLatch(1);
        AtomicInteger bodyCalls = new AtomicInteger();
        ExecutionPhaseHintFuture<Integer> queued = ExecutionPhaseHintFuture.create(bodyCalls::incrementAndGet);
        try {
            executor.execute(() -> {
                blockerEntered.countDown();
                Uninterruptibles.awaitUninterruptibly(blockerRelease);
            });
            assertThat(blockerEntered.await(5, TimeUnit.SECONDS)).isTrue();

            executor.execute(queued);
            assertThat(executor.getQueue()).containsExactly((Runnable) queued);
            assertThat(queued.cancel(true)).isTrue();
            assertThat(queued.phase()).isEqualTo(ExecutionPhase.CANCELLED_BEFORE_RUN);

            blockerRelease.countDown();
            executor.shutdown();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            assertThat(bodyCalls).hasValue(0);
            assertThat(queued.isCancelled()).isTrue();
            assertThat(queued.phase()).isEqualTo(ExecutionPhase.CANCELLED_BEFORE_RUN);
        } finally {
            blockerRelease.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    public void runningCancellationRemainsQueryableUntilCleanupFinishes() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutionPhaseHintFuture<Integer> future = ExecutionPhaseHintFuture.create(() -> {
            entered.countDown();
            release.await();
            return 1;
        });
        Thread runner = new Thread(future);
        runner.setDaemon(true);
        try {
            runner.start();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(future.phase()).isEqualTo(ExecutionPhase.RUNNING);
            assertThat(future.cancel(false)).isTrue();
            assertThat(future.phase()).isEqualTo(ExecutionPhase.CANCEL_REQUESTED_RUNNING);
            assertThat(runner.isAlive()).isTrue();
        } finally {
            release.countDown();
            runner.join(5000);
        }
        assertThat(runner.isAlive()).isFalse();
        assertThat(future.phase()).isEqualTo(ExecutionPhase.TERMINAL);
    }

    @Test
    public void phaseQueryPreservesTheCallersInterruptFlag() throws Exception {
        ExecutionPhaseHintFuture<Integer> future = ExecutionPhaseHintFuture.create(() -> 1);
        AtomicReference<ExecutionPhase> observed = new AtomicReference<>();
        AtomicBoolean preserved = new AtomicBoolean();
        Thread caller = new Thread(() -> {
            Thread.currentThread().interrupt();
            observed.set(future.phase());
            preserved.set(Thread.currentThread().isInterrupted());
        });
        caller.setDaemon(true);
        caller.start();
        caller.join(5000);
        assertThat(caller.isAlive()).isFalse();
        assertThat(observed.get()).isEqualTo(ExecutionPhase.SUBMITTED);
        assertThat(preserved).isTrue();
    }

    @Test
    public void submissionFailureClaimPreventsRunningAndSurvivesCancellation() {
        AtomicInteger calls = new AtomicInteger();
        ExecutionPhaseHintFuture<Integer> future = ExecutionPhaseHintFuture.create(calls::incrementAndGet);
        RejectedExecutionException rejection = new RejectedExecutionException("rejected");
        assertThat(future.claimSubmissionFailure(rejection)).isTrue();
        assertThat(future.phase()).isEqualTo(ExecutionPhase.TERMINAL);
        assertThat(future.isDone()).isFalse();
        assertThat(future.cancel(false)).isTrue();
        future.settleSubmissionFailure();
        future.run();
        assertThat(future.submissionFailure()).hasCause(rejection);
        assertThat(future.phase()).isEqualTo(ExecutionPhase.TERMINAL);
        assertThat(calls).hasValue(0);
        assertThat(future.claimSubmissionFailure(rejection)).isFalse();
    }

    @Test
    public void runningTaskCannotBeClaimedAsSubmissionFailureOrRunTwice() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        ExecutionPhaseHintFuture<Integer> future = ExecutionPhaseHintFuture.create(() -> {
            calls.incrementAndGet();
            entered.countDown();
            release.await();
            return 1;
        });
        Thread runner = new Thread(future);
        runner.setDaemon(true);
        try {
            runner.start();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(future.claimSubmissionFailure(new RejectedExecutionException("late")))
                    .isFalse();
            future.run();
            assertThat(future.phase()).isEqualTo(ExecutionPhase.RUNNING);
        } finally {
            release.countDown();
            runner.join(5000);
        }
        assertThat(runner.isAlive()).isFalse();
        future.run();
        assertThat(calls).hasValue(1);
        assertThat(future.isDone()).isTrue();
        assertThat(future.get()).isEqualTo(1);
        assertThat(future.phase()).isEqualTo(ExecutionPhase.TERMINAL);
    }

    @Test
    public void cancelAndRunRaceDoesNotRegressTheTerminalPhase() throws Exception {
        for (int attempt = 0; attempt < 100; attempt++) {
            AtomicInteger calls = new AtomicInteger();
            ExecutionPhaseHintFuture<Integer> future = ExecutionPhaseHintFuture.create(calls::incrementAndGet);
            CountDownLatch start = new CountDownLatch(1);
            Thread runner = new Thread(() -> {
                awaitUninterruptibly(start);
                future.run();
            });
            Thread canceller = new Thread(() -> {
                awaitUninterruptibly(start);
                future.cancel(false);
            });
            runner.setDaemon(true);
            canceller.setDaemon(true);
            runner.start();
            canceller.start();
            start.countDown();
            runner.join(5000);
            canceller.join(5000);
            assertThat(runner.isAlive()).isFalse();
            assertThat(canceller.isAlive()).isFalse();
            assertThat(future.phase()).isIn(ExecutionPhase.CANCELLED_BEFORE_RUN, ExecutionPhase.TERMINAL);
            assertThat(calls.get()).isBetween(0, 1);
            if (future.phase() == ExecutionPhase.CANCELLED_BEFORE_RUN) {
                assertThat(calls).hasValue(0);
            }
            assertThat(future.callableReleased()).isTrue();
        }
    }

    /* The claim/cancel race window: run() has claimed the phase (SUBMITTED -> RUNNING) and is
     * parked inside claimExecution() when the cancellation commits. afterDone() must win the
     * execution slot through skipExecutionIfPending() — marking it SKIPPED and releasing the
     * callable — before the runner's claim resumes, so the resumed claim loses, user code never
     * runs, and the reference is already gone while the runner is still parked. The gate stubs
     * only the claim's timing; the claim itself and every skip/release step run for real. */
    @SuppressWarnings({"DoNotMock", "ForOverride"})
    @Test
    public void aCancellationLandingBetweenThePhaseClaimAndTheExecutionClaimSkipsUserCodeAndReleasesTheCallable()
            throws Exception {
        CountDownLatch claimEntered = new CountDownLatch(1);
        CountDownLatch claimRelease = new CountDownLatch(1);
        AtomicInteger userCodeCalls = new AtomicInteger();
        ExecutionRecord slot = PreparedStates.trackedSlot("claim-race");
        ExecutionRecord gated = spy(slot);
        doAnswer(invocation -> {
                    claimEntered.countDown();
                    awaitUninterruptibly(claimRelease);
                    return invocation.callRealMethod();
                })
                .when(gated)
                .claim();
        ExecutionPhaseHintFuture<Void> future = ExecutionPhaseHintFuture.create(
                () -> {
                    userCodeCalls.incrementAndGet();
                    return null;
                },
                gated);
        Thread runner = new Thread(future::run);
        runner.setDaemon(true);
        try {
            runner.start();
            assertThat(claimEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(future.phase()).isEqualTo(ExecutionPhase.RUNNING);
            assertThat(future.cancel(true)).isTrue();
            assertThat(future.phase()).isEqualTo(ExecutionPhase.CANCEL_REQUESTED_RUNNING);
            // The cancellation won the slot while the runner is still parked in the claim.
            assertThat(slot.state()).isEqualTo(ExecutionState.SKIPPED);
            assertThat(future.callableReleased()).isTrue();
        } finally {
            claimRelease.countDown();
            runner.join(5000);
        }
        assertThat(runner.isAlive()).isFalse();
        assertThat(userCodeCalls).hasValue(0);
        assertThat(future.isCancelled()).isTrue();
        assertThat(future.callableReleased()).isTrue();
        assertThat(future.phase()).isEqualTo(ExecutionPhase.TERMINAL);
        assertThat(slot.state()).isEqualTo(ExecutionState.SKIPPED);
        assertThat(slot.isOutstanding()).isFalse();
    }

    // Delay the real cleanup method; no Future result or cancellation behavior is stubbed.
    @SuppressWarnings({"DoNotMock", "ForOverride"})
    @Test
    public void delayedCancellationCleanupCannotRegressTerminal() throws Exception {
        CountDownLatch executionEntered = new CountDownLatch(1);
        CountDownLatch executionRelease = new CountDownLatch(1);
        CountDownLatch cleanupEntered = new CountDownLatch(1);
        CountDownLatch cleanupRelease = new CountDownLatch(1);
        Callable<Integer> task = () -> {
            executionEntered.countDown();
            executionRelease.await();
            return 1;
        };
        // A shallow spy copies the completion object, whose callbacks still target the original.
        // Construct the spy itself so the real cancel(false) reaches this afterDone gate.
        @SuppressWarnings("unchecked")
        ExecutionPhaseHintFuture<Integer> future = mock(
                ExecutionPhaseHintFuture.class,
                withSettings()
                        .useConstructor(task, null, (BooleanSupplier) () -> false)
                        .defaultAnswer(CALLS_REAL_METHODS));
        doAnswer(invocation -> {
                    cleanupEntered.countDown();
                    Uninterruptibles.awaitUninterruptibly(cleanupRelease);
                    return invocation.callRealMethod();
                })
                .when(future)
                .afterDone();
        Thread runner = new Thread(future);
        Thread canceller = new Thread(() -> future.cancel(false));
        runner.setDaemon(true);
        canceller.setDaemon(true);
        try {
            runner.start();
            assertThat(executionEntered.await(5, TimeUnit.SECONDS)).isTrue();
            canceller.start();
            assertThat(cleanupEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(future.phase()).isEqualTo(ExecutionPhase.CANCEL_REQUESTED_RUNNING);
            executionRelease.countDown();
            runner.join(5000);
            assertThat(runner.isAlive()).isFalse();
            assertThat(future.phase()).isEqualTo(ExecutionPhase.TERMINAL);
        } finally {
            executionRelease.countDown();
            cleanupRelease.countDown();
            runner.join(5000);
            canceller.join(5000);
        }
        assertThat(canceller.isAlive()).isFalse();
        assertThat(future.phase()).isEqualTo(ExecutionPhase.TERMINAL);
    }

    /** Waits for a test gate while preserving the thread's eventual interrupt status. */
    private static void awaitUninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** Verifies that cancellation is visible on the exact runnable held by the executor queue. */
    @Test
    public void submittedFutureIsTheQueuedRunnableAndCanBePurged() throws Exception {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 60, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        ListeningExecutorService listeningPool = MoreExecutors.listeningDecorator(pool);
        LinkedBlockingQueue<ListenableFuture<Integer>> completions = new LinkedBlockingQueue<>();
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);

        try {
            ListenableFuture<Integer> running = submit(listeningPool, completions, () -> {
                workerStarted.countDown();
                releaseWorker.await();
                return 0;
            });
            assertThat(workerStarted.await(5, TimeUnit.SECONDS)).isTrue();

            ListenableFuture<Integer> queued = submit(listeningPool, completions, () -> 1);

            assertThat(pool.getQueue()).containsExactly((Runnable) queued);
            assertThat(queued.cancel(false)).isTrue();
            assertThat(completions.take()).isSameAs(queued);

            pool.purge();
            assertThat(pool.getQueue()).isEmpty();
            releaseWorker.countDown();
            assertThat(running.get(5, TimeUnit.SECONDS)).isZero();
        } finally {
            releaseWorker.countDown();
            pool.shutdownNow();
        }
    }

    /** Verifies completed futures enter the completion queue in finish order with their values. */
    @Test
    public void submittedFuturesEnterTheCompletionQueue() throws Exception {
        LinkedBlockingQueue<ListenableFuture<Integer>> completions = new LinkedBlockingQueue<>();
        ListenableFuture<Integer> first = submit(Runnable::run, completions, () -> 42);
        ListenableFuture<Integer> second = submit(Runnable::run, completions, () -> 7);

        assertThat(completions.take()).isSameAs(first);
        assertThat(completions.poll()).isSameAs(second);
        assertThat(completions.poll(10, TimeUnit.MILLISECONDS)).isNull();
        assertThat(first.get()).isEqualTo(42);
        assertThat(second.get()).isEqualTo(7);
        assertThat(completions).isEmpty();
    }

    /** Verifies that rejected tasks are not reported as completed. */
    @Test
    public void rejectedSubmissionDoesNotEnterTheCompletionQueue() {
        Executor rejectingExecutor = command -> {
            throw new RejectedExecutionException("rejected");
        };
        LinkedBlockingQueue<ListenableFuture<Integer>> completions = new LinkedBlockingQueue<>();

        assertThatThrownBy(() -> submit(rejectingExecutor, completions, () -> 1))
                .isInstanceOf(RejectedExecutionException.class)
                .hasMessage("rejected");
        assertThat(completions.poll()).isNull();
    }

    /** A pending rendering names the task and its phase hint through Guava's pendingToString hook. */
    @Test
    public void aPendingRenderingNamesTheTaskAndPhaseHint() {
        ExecutionPhaseHintFuture<Integer> untracked = ExecutionPhaseHintFuture.create(() -> 1);
        assertThat(untracked.toString())
                .contains(ExecutionPhaseHintFuture.class.getName() + "@")
                .contains("status=PENDING", "task='<untracked>'", "phase=SUBMITTED");
        assertThat(untracked.cancel(false)).isTrue();

        MultiTaskContext unit = MultiTaskContext.resolve(MultiTaskContext.resolution(
                BatchOptions.timeout("orders", Duration.ofSeconds(30)).spec(), 1));
        ExecutionExitTracker tracker = ExecutionExitTracker.create(1);
        ExecutionPhaseHintFuture<Integer> named = ExecutionPhaseHintFuture.create(() -> 1, tracker.register(unit));
        assertThat(named.toString()).contains("status=PENDING", "task='orders'", "phase=SUBMITTED");
        assertThat(named.cancel(false)).isTrue();
    }
}
