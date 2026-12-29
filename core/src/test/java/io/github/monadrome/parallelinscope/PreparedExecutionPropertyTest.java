package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.junit.jupiter.api.Assertions.*;

import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.Uninterruptibles;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Tests handoff, execution and publication at independently observable boundaries. */
class PreparedExecutionPropertyTest {
    private static final class Prepared {
        final MultiTaskContext scope = PreparedStates.singleTaskScope("task");
        final ExecutionRecord record = ExecutionExitTracker.create(1).register(scope);
        final TaskExecutionContext context = new TaskExecutionContext(scope, 0, 0, record);
        final ExecutionPhaseHintFuture<Object> command;
        final Task<Object> task;

        Prepared(Callable<Object> body) {
            command = TaskSubmissions.prepare(context, body);
            task = Task.of(scope.name(), scope.cancellationToken(), command);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void handoffPreservesIdentityAndOnlyTheFirstRunCanEnter(boolean interrupt) throws Exception {
        for (boolean early : List.of(true, false)) {
            for (boolean fail : List.of(true, false)) {
                String input = "cancelFirst=" + early + " failure=" + fail;
                AtomicInteger calls = new AtomicInteger();
                Object value = new Object();
                Exception failure = new Exception();
                Prepared prepared = new Prepared(() -> {
                    calls.incrementAndGet();
                    if (fail) throw failure;
                    return value;
                });
                List<Runnable> commands = new ArrayList<>();
                ExecutorService direct = MoreExecutors.newDirectExecutorService();
                AtomicInteger submissions = new AtomicInteger();
                try {
                    prepared.command.submitPrepared(new ForwardingExecutorService() {
                        @Override
                        protected ExecutorService delegate() {
                            return direct;
                        }

                        @Override
                        public void execute(Runnable command) {
                            commands.add(command);
                        }

                        @Override
                        public Future<?> submit(Runnable command) {
                            submissions.incrementAndGet();
                            return super.submit(command);
                        }
                    });
                } finally {
                    direct.shutdownNow();
                }
                assertEquals(0, submissions.get(), input);
                assertEquals(1, commands.size(), input);
                assertSame(prepared.command, commands.get(0), input);
                assertEquals(ExecutionPhase.SUBMITTED, prepared.command.phase(), input);
                assertFalse(prepared.command.callableReleased(), input);
                if (early) assertTrue(prepared.task.cancel(interrupt), input);
                commands.get(0).run();
                assertFalse(prepared.task.cancel(interrupt), input);
                commands.get(0).run();
                assertEquals(early ? 0 : 1, calls.get(), input);
                assertEquals(
                        early ? ExecutionPhase.CANCELLED_BEFORE_RUN : ExecutionPhase.TERMINAL,
                        prepared.command.phase(),
                        input);
                assertEquals(early ? ExecutionState.SKIPPED : ExecutionState.EXITED, prepared.record.state(), input);
                assertTrue(prepared.command.callableReleased(), input);
                assertEquals(early, prepared.task.isCancelled(), input);
                assertEquals(early && interrupt, prepared.command.wasInterrupted(), input);
                TaskExitObservation<Object> exit = verifyNotNull(Futures.getDone(prepared.task.completionFuture()));
                if (early)
                    assertEquals(
                            TaskTermination.Kind.CANCELLED, exit.termination().kind(), input);
                else if (fail) assertSame(failure, exit.failure(), input);
                else assertSame(value, exit.result(), input);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void abandoningAWindowReleasesTheCaptureSeparatelyFromTransportSettlement(boolean interrupt) throws Exception {
        for (int lateRuns = 0; lateRuns <= 2; lateRuns++) {
            AtomicInteger calls = new AtomicInteger();
            Prepared prepared = new Prepared(calls::incrementAndGet);
            prepared.command.skipExecution();
            String input = "runsBeforeCancellation=" + lateRuns;
            assertTrue(prepared.command.callableReleased(), input);
            assertEquals(ExecutionState.SKIPPED, prepared.record.state());
            assertFalse(prepared.task.isDone());
            assertFalse(prepared.task.completionFuture().isDone());
            for (int attempt = 0; attempt < lateRuns; attempt++) {
                prepared.command.run();
                assertEquals(0, calls.get(), input);
                assertFalse(prepared.task.isDone(), input);
                assertFalse(prepared.task.completionFuture().isDone(), input);
            }
            assertTrue(prepared.task.cancel(interrupt), input);
            prepared.command.run();
            assertEquals(0, calls.get(), input);
            assertEquals(interrupt, prepared.command.wasInterrupted(), input);
            assertEquals(ExecutionState.SKIPPED, prepared.record.state(), input);
            assertEquals(
                    TaskTermination.Kind.CANCELLED,
                    verifyNotNull(Futures.getDone(prepared.task.completionFuture()))
                            .termination()
                            .kind());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"success", "failure", "cancel", "interrupt"})
    void observationWaitsForExitAndAllReadOnlyViewsShareTheSnapshot(String event) throws Exception {
        boolean cancel = event.equals("cancel") || event.equals("interrupt");
        for (boolean failAfterCancel : List.of(false, true)) {
            if (!cancel && failAfterCancel) continue;
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicBoolean released = new AtomicBoolean();
            Exception failure = new Exception("body");
            Object value = new Object();
            Prepared prepared = new Prepared(() -> {
                entered.countDown();
                released.set(Uninterruptibles.awaitUninterruptibly(release, 5, TimeUnit.SECONDS));
                if (event.equals("failure") || failAfterCancel) throw failure;
                return value;
            });
            Task<Object> second = Task.of("task", prepared.scope.cancellationToken(), prepared.command);
            ListenableFuture<TaskExitObservation<Object>> firstView = prepared.task.completionFuture();
            ListenableFuture<TaskExitObservation<Object>> secondView = second.completionFuture();
            assertFalse(firstView.cancel(true));
            assertFalse(secondView.cancel(false));
            assertFalse(prepared.command.isDone());
            ExecutorService worker = Executors.newSingleThreadExecutor();
            try {
                Future<?> returned = worker.submit(prepared.command);
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS));
                    if (cancel) assertTrue(prepared.task.cancel(event.equals("interrupt")));
                    assertFalse(firstView.cancel(false));
                    assertFalse(secondView.cancel(true));
                    assertEquals(cancel, second.isCancelled());
                    assertEquals(cancel, second.terminationFuture().isDone());
                    assertEquals(
                            cancel ? ExecutionPhase.CANCEL_REQUESTED_RUNNING : ExecutionPhase.RUNNING,
                            prepared.command.phase());
                    assertEquals(ExecutionState.CLAIMED, prepared.record.state());
                    assertFalse(prepared.command.callableReleased());
                    assertFalse(firstView.isDone());
                    assertFalse(secondView.isDone());
                } finally {
                    release.countDown();
                }
                returned.get(5, TimeUnit.SECONDS);
                assertTrue(released.get());
                assertTrue(prepared.command.callableReleased());
                assertEquals(ExecutionState.EXITED, prepared.record.state());
                assertEquals(ExecutionPhase.TERMINAL, prepared.command.phase());
                assertFalse(firstView.cancel(true));
                assertFalse(secondView.cancel(false));
                TaskExitObservation<Object> exit = verifyNotNull(Futures.getDone(firstView));
                assertSame(exit, Futures.getDone(secondView));
                assertEquals(cancel, prepared.task.isCancelled());
                if (cancel)
                    assertEquals(
                            TaskTermination.Kind.CANCELLED, exit.termination().kind());
                else if (event.equals("failure")) assertSame(failure, exit.failure());
                else assertSame(value, exit.result());
            } finally {
                worker.shutdownNow();
                assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void nestedRunsRestoreEachBorrowersEntryFlag(boolean entry) throws Exception {
        for (boolean outerSets : List.of(false, true)) {
            for (String effect : List.of("set", "clear", "failure", "selfCancel")) {
                String input = "outerSets=" + outerSets + " inner=" + effect;
                List<Boolean> seen = new ArrayList<>();
                AtomicReference<ExecutionPhaseHintFuture<Object>> self = new AtomicReference<>();
                Exception failure = new Exception();
                Prepared inner = new Prepared(() -> {
                    seen.add(Thread.currentThread().isInterrupted());
                    if (effect.equals("set")) Thread.currentThread().interrupt();
                    if (effect.equals("clear")) Thread.interrupted();
                    if (effect.equals("selfCancel")) verifyNotNull(self.get()).cancel(true);
                    if (effect.equals("failure")) throw failure;
                    return null;
                });
                self.set(inner.command);
                Prepared outer = new Prepared(() -> {
                    seen.add(Thread.currentThread().isInterrupted());
                    if (outerSets) Thread.currentThread().interrupt();
                    inner.command.run();
                    seen.add(Thread.currentThread().isInterrupted());
                    return null;
                });
                Prepared next = new Prepared(() -> Thread.currentThread().isInterrupted());
                try {
                    if (entry) Thread.currentThread().interrupt();
                    outer.command.run();
                    assertEquals(entry, Thread.currentThread().isInterrupted(), input);
                    next.command.run();
                    assertEquals(entry, Thread.currentThread().isInterrupted(), input);
                    assertEquals(List.of(false, false, outerSets), seen, input);
                    assertTrue(verifyNotNull(outer.task.termination()).successful(), input);
                    assertEquals(false, Futures.getDone(next.task), input);
                    assertEquals(effect.equals("selfCancel"), inner.task.isCancelled(), input);
                    assertSame(effect.equals("failure") ? failure : null, inner.task.failure(), input);
                } finally {
                    Thread.interrupted();
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRejectedFlagRestoreStillLeavesAReadableTerminalResult(boolean fail) throws Exception {
        for (boolean refuse : List.of(false, true)) {
            Object value = new Object();
            Exception body = new Exception("body");
            Prepared prepared = new Prepared(() -> {
                if (fail) throw body;
                return value;
            });
            SecurityException denied = new SecurityException("restore");
            AtomicReference<Throwable> observed = new AtomicReference<>();
            AtomicBoolean restored = new AtomicBoolean();
            Thread worker =
                    new Thread(() -> {
                        Thread.currentThread().interrupt();
                        try {
                            prepared.command.run();
                        } catch (SecurityException failure) {
                            observed.set(failure);
                        } finally {
                            restored.set(Thread.currentThread().isInterrupted());
                        }
                    }) {
                        private boolean initialized;

                        @Override
                        public void interrupt() {
                            if (initialized && refuse) throw denied;
                            initialized = true;
                            super.interrupt();
                        }
                    };
            worker.setDaemon(true);
            worker.start();
            worker.join(5000);
            assertFalse(worker.isAlive());
            assertSame(refuse ? denied : null, observed.get(), "refuse=" + refuse);
            assertEquals(!refuse, restored.get(), "refuse=" + refuse);
            assertEquals(ExecutionPhase.TERMINAL, prepared.command.phase());
            assertEquals(ExecutionState.EXITED, prepared.record.state());
            assertTrue(prepared.command.callableReleased());
            if (fail)
                assertSame(
                        body,
                        assertThrows(ExecutionException.class, () -> Futures.getDone(prepared.task))
                                .getCause());
            else assertSame(value, Futures.getDone(prepared.task));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failureClassificationDependsOnWhereTheSameThrowableEscapes(boolean handoff) throws Exception {
        for (Throwable failure : List.of(
                new RejectedExecutionException(), new IllegalStateException(), new Exception(), new AssertionError())) {
            String input = failure.getClass().getName();
            AtomicInteger calls = new AtomicInteger();
            Prepared prepared = new Prepared(() -> {
                calls.incrementAndGet();
                PreparedStates.throwUnchecked(failure);
                return null;
            });
            prepared.command.submitPrepared(command -> {
                if (handoff) PreparedStates.throwUnchecked(failure);
                else command.run();
            });
            assertEquals(handoff ? 0 : 1, calls.get(), input);
            assertEquals(handoff ? ExecutionState.SKIPPED : ExecutionState.EXITED, prepared.record.state(), input);
            assertTrue(prepared.command.callableReleased(), input);
            TaskExitObservation<Object> exit = verifyNotNull(Futures.getDone(prepared.task.completionFuture()));
            assertEquals(
                    handoff ? FailureCause.Kind.SUBMISSION_REJECTED : FailureCause.Kind.USER_CODE_FAILURE,
                    verifyNotNull(exit.termination().failureCause()).kind(),
                    input);
            assertSame(exit.failure(), prepared.task.failure(), input);
            if (handoff) {
                assertSame(
                        failure,
                        assertInstanceOf(SubmissionException.class, exit.failure())
                                .getCause(),
                        input);
                assertEquals(0, exit.startTimeNanos(), input);
                assertEquals(0, exit.endTimeNanos(), input);
            } else assertSame(failure, exit.failure(), input);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "cancel", "interrupt"})
    void rejectionClaimSurvivesTransportCancellationAndLateExecution(String event) throws Exception {
        for (boolean delayedRun : List.of(false, true)) {
            AtomicInteger calls = new AtomicInteger();
            Prepared prepared = new Prepared(calls::incrementAndGet);
            RejectedExecutionException cause = new RejectedExecutionException();
            assertTrue(prepared.command.claimSubmissionFailure(cause));
            SubmissionException recorded = verifyNotNull(prepared.command.submissionFailure());
            assertSame(cause, recorded.getCause());
            assertSame(recorded, prepared.task.failure());
            assertSame(
                    recorded,
                    verifyNotNull(Futures.getDone(prepared.task.completionFuture()))
                            .failure());
            assertFalse(prepared.task.isDone());
            boolean cancel = !event.equals("none");
            if (cancel) assertTrue(prepared.task.cancel(event.equals("interrupt")));
            if (delayedRun) prepared.command.run();
            prepared.command.settleSubmissionFailure();
            assertEquals(cancel, prepared.task.isCancelled());
            assertEquals(0, calls.get());
            assertEquals(ExecutionState.SKIPPED, prepared.record.state());
            ImmediateResult<Object> result = ImmediateResult.fromTask(prepared.task);
            assertTrue(verifyNotNull(result.failureCause()).submissionRejected());
            assertSame(recorded, result.throwable());
            assertSame(
                    recorded,
                    verifyNotNull(Futures.getDone(prepared.task.completionFuture()))
                            .failure());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlySynchronousExecutionOnTheSubmittingThreadViolatesAnInlineGuard(boolean guarded) throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            for (String timing : List.of("inline", "deferred", "worker")) {
                AtomicInteger calls = new AtomicInteger();
                Prepared prepared = new Prepared(calls::incrementAndGet);
                if (guarded) prepared.command.forbidInlineExecution();
                Queue<Runnable> queue = new ArrayDeque<>();
                if (timing.equals("inline")) prepared.command.submitPrepared(Runnable::run);
                else if (timing.equals("deferred")) {
                    prepared.command.submitPrepared(queue::add);
                    queue.remove().run();
                } else {
                    prepared.command.submitPrepared(command -> {
                        try {
                            worker.submit(command).get(5, TimeUnit.SECONDS);
                        } catch (Exception failure) {
                            throw new AssertionError(failure);
                        }
                    });
                }
                boolean rejected = guarded && timing.equals("inline");
                assertEquals(rejected ? 0 : 1, calls.get(), timing);
                assertTrue(prepared.record.terminal().isDone(), timing);
                if (rejected) {
                    assertTrue(
                            verifyNotNull(verifyNotNull(prepared.task.termination())
                                            .failureCause())
                                    .submissionRejected(),
                            timing);
                    assertInstanceOf(
                            RejectedExecutionException.class,
                            verifyNotNull(prepared.task.failure()).getCause(),
                            timing);
                } else assertEquals(1, Futures.getDone(prepared.task), timing);
            }
        } finally {
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
