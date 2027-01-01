package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static io.github.monadrome.parallelinscope.CancellationFailureProbe.whileLocked;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The lightweight observation barrier preserves publication, freezing, and optional-view semantics. */
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TaskBatchObservationBarrierTest {

    @Test
    void combinedResultWaitsForSubmissionEvenWithZeroCleanupBudget() throws Exception {
        CountDownLatch waiting = new CountDownLatch(1);
        SettableFuture<@Nullable Void> submitted = SettableFuture.create();
        ListenableFuture<@Nullable Void> submission = new SimpleForwardingListenableFuture<@Nullable Void>(submitted) {
            @Override
            public @Nullable Void get() throws InterruptedException, ExecutionException {
                waiting.countDown();
                return super.get();
            }
        };
        CancellationToken token = CancellationToken.create();
        TaskBatch<Integer> batch = PreparedStates.batchOver(
                token, Collections.singletonList(Futures.immediateFuture(7)), Duration.ZERO, submission);
        Task<Integer> terminal = Task.of("terminal", token, Futures.immediateFuture(14));
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<BatchCombinedResult<Integer, Integer>> frozen = caller.submit(() -> batch.finishCombined(terminal));
            assertThat(waiting.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(frozen.isDone()).isFalse();

            submitted.set(null);
            BatchCombinedResult<Integer, Integer> result = frozen.get(5, TimeUnit.SECONDS);
            assertThat(result.batchResult().valuesOrThrow()).containsExactly(7);
            assertThat(result.terminalValueOrThrow()).isEqualTo(14);
        } finally {
            submitted.set(null);
            caller.shutdownNow();
        }
    }

    /** A terminal task still waits within the cleanup budget for its final observation. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void finishWaitsForObservationPublication(boolean combined) throws Exception {
        SettableFuture<@Nullable Void> publication = SettableFuture.create();
        TaskBatch<Integer> batch = batch(publication, Duration.ofSeconds(5), snapshot());
        Task<Integer> terminal = (Task<Integer>) batch(Futures.immediateVoidFuture(), Duration.ZERO, snapshot())
                .results()
                .get(0);
        ExecutorService caller = Executors.newSingleThreadExecutor();
        CountDownLatch finishing = new CountDownLatch(1);
        List<Runnable> warnings = new ArrayList<>();
        try (ParRuntime runtime =
                ParRuntime.builder().announcements(warnings::add).build()) {
            Future<TaskBatchResult<Integer>> frozen = caller.submit(() -> {
                finishing.countDown();
                return combined
                        ? batch.combinedExit(terminal).finish(runtime, null).batchResult()
                        : batch.exit().finish(runtime, null);
            });
            assertThat(finishing.await(2, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> frozen.get(100, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            publication.set(null);
            TaskBatchResult<Integer> result = frozen.get(2, TimeUnit.SECONDS);
            assertThat(result.valuesOrThrow()).containsExactly(7);
            assertThat(warnings).isEmpty();
            assertThat(result.completions()).doesNotContainNull();
            assertThat(result.completions().get(0).endTimeNanos()).isEqualTo(3);
        } finally {
            publication.set(null);
            caller.shutdownNow();
        }
    }

    /** Holding publication through the whole budget distinguishes a measured wait from a missing sample. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void scopeTimingIncludesWaitingForPublication(boolean combined) {
        Duration grace = Duration.ofMillis(20);
        SettableFuture<@Nullable Void> publication = SettableFuture.create();
        TaskBatch<Integer> batch = batch(publication, grace, snapshot());
        Task<Integer> terminal = (Task<Integer>) batch(Futures.immediateVoidFuture(), Duration.ZERO, snapshot())
                .results()
                .get(0);
        ScopeTiming timing = new ScopeTiming();
        List<Runnable> warnings = new ArrayList<>();
        try (ParRuntime runtime =
                ParRuntime.builder().announcements(warnings::add).build()) {
            TaskBatchResult<Integer> frozen = combined
                    ? batch.combinedExit(terminal).finish(runtime, timing).batchResult()
                    : batch.exit().finish(runtime, timing);
            assertThat(frozen.unexitedExecutions()).isEmpty();
            assertThat(warnings).hasSize(1);
            assertThat(frozen.completions()).containsExactly((TaskExitObservation<Integer>) null);
            assertThat(timing.cleanupNanos()).isGreaterThanOrEqualTo(grace.toNanos());
            assertThat(timing.elapsedNanos()).isGreaterThanOrEqualTo(timing.cleanupNanos());
        } finally {
            publication.set(null);
        }
    }

    /** A published element leaves the entire cleanup budget for the terminal observation. */
    @Test
    void combinedTimingIncludesWaitingForTerminalPublication() {
        Duration grace = Duration.ofMillis(20);
        SettableFuture<@Nullable Void> publication = SettableFuture.create();
        TaskBatch<Integer> batch = batch(Futures.immediateVoidFuture(), grace, snapshot());
        Task<Integer> terminal = (Task<Integer>)
                batch(publication, Duration.ZERO, snapshot()).results().get(0);
        ScopeTiming timing = new ScopeTiming();
        List<Runnable> warnings = new ArrayList<>();
        try (ParRuntime runtime =
                ParRuntime.builder().announcements(warnings::add).build()) {
            BatchCombinedResult<Integer, Integer> frozen =
                    batch.combinedExit(terminal).finish(runtime, timing);
            assertThat(frozen.batchResult().completions()).doesNotContainNull();
            assertThat(frozen.terminalValueOrThrow()).isEqualTo(7);
            assertThat(frozen.terminal()).isNull();
            assertThat(frozen.unexitedExecutions()).isEmpty();
            assertThat(warnings).hasSize(1);
            assertThat(timing.cleanupNanos()).isGreaterThanOrEqualTo(grace.toNanos());
            assertThat(timing.elapsedNanos()).isGreaterThanOrEqualTo(timing.cleanupNanos());
        } finally {
            publication.set(null);
        }
    }

    /** Admission release and caller-side accounting can run long after the result is frozen. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void scopeTimingStopsAtFreeze(boolean combined) throws Exception {
        TaskBatch<Integer> batch = batch(Futures.immediateVoidFuture(), Duration.ZERO, snapshot());
        Task<Integer> terminal = (Task<Integer>) batch(Futures.immediateVoidFuture(), Duration.ZERO, snapshot())
                .results()
                .get(0);
        ScopeTiming timing = new ScopeTiming();
        TaskBatchResult<Integer> result =
                combined ? batch.finishCombined(terminal, timing).batchResult() : batch.finishWithTiming(timing);
        long frozen = timing.elapsedNanos();
        assertThat(result.valuesOrThrow()).containsExactly(7);
        assertThat(frozen).isGreaterThanOrEqualTo(timing.cleanupNanos());
        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            other.submit(() -> 1).get(2, TimeUnit.SECONDS);
            assertThat(timing.elapsedNanos()).isEqualTo(frozen);
        } finally {
            other.shutdownNow();
        }
    }

    /** Concurrent internal observers receive one read-only view with the original snapshot objects. */
    @Test
    void concurrentReadersShareOneReadOnlyObservationFuture() throws Exception {
        SettableFuture<@Nullable Void> publication = SettableFuture.create();
        TaskExitObservation<Integer> snapshot = snapshot();
        TaskBatch<Integer> batch = batch(publication, Duration.ofSeconds(5), snapshot);
        ExecutorService callers = Executors.newFixedThreadPool(2);
        try {
            List<Future<ListenableFuture<List<TaskExitObservation<Integer>>>>> requests = new ArrayList<>();
            for (int reader = 0; reader < 12; reader++) {
                requests.add(callers.submit(batch::observationsFuture));
            }
            ListenableFuture<List<TaskExitObservation<Integer>>> view =
                    requests.get(0).get(2, TimeUnit.SECONDS);
            for (Future<ListenableFuture<List<TaskExitObservation<Integer>>>> request : requests) {
                assertThat(request.get(2, TimeUnit.SECONDS)).isSameAs(view);
            }
            assertThat(view.cancel(true)).isFalse();
            assertThatThrownBy(() -> view.get(0, TimeUnit.NANOSECONDS))
                    .isInstanceOf(TimeoutException.class)
                    .hasMessageContaining("waiting for observation publication");
            publication.set(null);
            assertThat(batch.awaitExecutionExit(Duration.ofSeconds(2))).isTrue();
            assertThat(view.isDone()).isTrue();
            List<TaskExitObservation<Integer>> observations = view.get(2, TimeUnit.SECONDS);
            assertThat(observations.get(0)).isSameAs(snapshot);
            assertThatThrownBy(observations::clear).isInstanceOf(UnsupportedOperationException.class);
        } finally {
            publication.set(null);
            callers.shutdownNow();
        }
    }

    /** A later publication cannot mutate a result frozen with a missing observation. */
    @Test
    void zeroGraceKeepsMissingObservationsFrozen() throws Exception {
        SettableFuture<@Nullable Void> publication = SettableFuture.create();
        TaskBatch<Integer> batch = batch(publication, Duration.ZERO, snapshot());
        TaskBatchResult<Integer> result = batch.finish();
        assertThat(result.completions()).containsExactly((TaskExitObservation<Integer>) null);
        publication.set(null);
        assertThat(batch.observationsFuture().get(2, TimeUnit.SECONDS)).hasSize(1);
        assertThat(result.completions()).containsExactly((TaskExitObservation<Integer>) null);
    }

    /** Only the terminal observation is missing. Even a failed delivery must wait for it and revoke first. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void missingTerminalPublicationWarnsAfterRevocation(boolean delivered) {
        SettableFuture<Void> publication = SettableFuture.create();
        BindingLifetime bindings = new BindingLifetime();
        TaskBatch<Integer> batch = PreparedStates.observedBatch(
                TaskObservation.of(TaskBatchObservationBarrierTest::snapshot, Futures.immediateVoidFuture()),
                Duration.ZERO,
                bindings);
        Task<Integer> terminal = (Task<Integer>)
                batch(publication, Duration.ZERO, snapshot()).results().get(0);
        List<Boolean> closedAtEnqueue = new ArrayList<>();
        List<Runnable> messages = new ArrayList<>();
        Logger log = Logger.getLogger(ParRuntime.class.getName());
        Handler handler = mock(Handler.class);
        log.addHandler(handler);
        try (ParRuntime runtime = ParRuntime.builder()
                .announcements(message -> {
                    closedAtEnqueue.add(bindings.closed());
                    messages.add(message);
                })
                .build()) {
            ScopeExit<Task<Integer>, BatchCombinedResult<Integer, Integer>> exit = batch.combinedExit(terminal);
            if (delivered) {
                BatchCombinedResult<Integer, Integer> result = exit.finish(runtime, null);
                assertThat(result.executionExitConfirmed()).isTrue();
                assertThat(result.terminal()).isNull();
                assertThat(result.terminalValueOrThrow()).isEqualTo(7);
            } else {
                exit.abort(runtime);
            }
            assertThat(closedAtEnqueue).containsExactly(true);
            assertThat(bindings.closed()).isTrue();
            // The diagnostic must describe the wait, even after publication has caught up.
            publication.set(null);
            messages.get(0).run();
            verify(handler)
                    .publish(argThat(record -> Level.WARNING.equals(record.getLevel())
                            && record.getMessage().contains("exit confirmed=true, observations ready=false")
                            && (delivered || record.getMessage().contains("Unconfirmed executions {}"))));
        } finally {
            log.removeHandler(handler);
            publication.set(null);
        }
    }

    /** The execution can finish and publish between the zero-budget checks. Neither records a timestamp. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void latePublicationIsReportedAsACheckOutcome(boolean delivered) {
        ExecutionExitTracker executions = ExecutionExitTracker.create(1);
        ExecutionRecord slot = executions.register(PreparedStates.singleTaskScope("late"));
        assertThat(slot.claim()).isTrue();
        SettableFuture<Void> observation = SettableFuture.create();
        ScopeExit<String, String> exit = new ScopeExit<>(
                "late",
                null,
                Duration.ZERO,
                executions,
                new BindingLifetime(),
                () -> "settled",
                (budget, start) -> {
                    slot.exited();
                    observation.set(null);
                    return ExecutionExitTracker.awaitSettledUninterruptibly(observation, budget, start, "late");
                },
                decision -> decision);
        Logger log = Logger.getLogger(ParRuntime.class.getName());
        Handler handler = mock(Handler.class);
        log.addHandler(handler);
        try (ParRuntime runtime =
                ParRuntime.builder().announcements(Runnable::run).build()) {
            if (delivered) {
                assertThat(exit.finish(runtime, null)).isEqualTo("settled");
            } else {
                exit.abort(runtime);
            }
            verify(handler)
                    .publish(argThat(record -> Level.WARNING.equals(record.getLevel())
                            && record.getMessage().contains("'late'")
                            && record.getMessage().contains("exit confirmed=false, observations ready=true")
                            && !record.getMessage().contains("Within budget")));
        } finally {
            log.removeHandler(handler);
        }
    }

    /** Both exits can encounter a thread factory that consumes a previously restored interrupt. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cleanupWarningPreservesInterrupt(boolean delivered) {
        SettableFuture<Void> publication = SettableFuture.create();
        TaskBatch<Integer> batch = batch(publication, Duration.ZERO, snapshot());
        List<Boolean> atSubmission = new ArrayList<>();
        try (ParRuntime runtime = ParRuntime.builder()
                .announcements(message -> atSubmission.add(Thread.interrupted()))
                .build()) {
            Thread.currentThread().interrupt();
            if (delivered) {
                batch.exit().finish(runtime, null);
            } else {
                batch.exit().abort(runtime);
            }
            boolean restored = Thread.interrupted();
            assertThat(atSubmission).containsExactly(true);
            assertThat(restored).isTrue();
        } finally {
            Thread.interrupted();
            publication.set(null);
        }
    }

    /** A broken snapshot must not lose a cleanup timeout or leak bindings. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFreezingErrorRevokesInputsAndRetainsTheWaitOutcome(boolean missingTerminal) {
        BindingLifetime owner = new BindingLifetime();
        TaskObservation<Integer> broken = TaskObservation.of(
                () -> {
                    throw new IllegalStateException("snapshot unavailable");
                },
                Futures.immediateVoidFuture());
        TaskBatch<Integer> batch = PreparedStates.observedBatch(broken, Duration.ZERO, owner);
        SettableFuture<Void> publication = SettableFuture.create();
        if (!missingTerminal) {
            publication.set(null);
        }
        Task<Integer> terminal = (Task<Integer>)
                batch(publication, Duration.ZERO, snapshot()).results().get(0);
        List<Boolean> revoked = new ArrayList<>();
        try (ParRuntime runtime = ParRuntime.builder()
                .announcements(message -> revoked.add(owner.closed()))
                .build()) {
            assertThatThrownBy(() -> batch.combinedExit(terminal).finish(runtime, null))
                    .isInstanceOf(AssertionError.class)
                    .hasRootCauseMessage("snapshot unavailable");
            assertThat(owner.closed()).isTrue();
            if (missingTerminal) {
                assertThat(revoked).containsExactly(true);
            } else {
                assertThat(revoked).isEmpty();
            }
        } finally {
            publication.set(null);
        }
    }

    /** A direct listener can cut short delivery after the element snapshot is already readable. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lateListReadsPublishedSnapshotsAfterAListenerError(boolean sharedInput) throws Exception {
        SettableFuture<Void> publication = SettableFuture.create();
        TaskExitObservation<Integer> snapshot = snapshot();
        TaskObservation<Integer> observation = TaskObservation.of(() -> snapshot, publication);
        AssertionError failure = new AssertionError("private listener detail");
        Runnable listener = () -> {
            throw failure;
        };
        TaskBatch<Integer> reader;
        if (sharedInput) {
            TaskBatch<Integer> first = batch(observation, Duration.ZERO);
            reader = TaskBatch.of(first.results());
            first.observationsFuture().addListener(listener, directExecutor());
        } else {
            observation.view().addListener(listener, directExecutor());
            reader = batch(observation, Duration.ZERO);
        }

        try (var log = new FailureLog(TaskObservation.class)) {
            assertThat(whileLocked(failure, () -> publication.set(null))).isTrue();
            assertThat(log.messages()).containsExactly("an observation listener failed with java.lang.AssertionError");
            assertThat(Futures.getDone(observation.view())).isSameAs(snapshot);
            assertThat(reader.awaitExecutionExit(Duration.ZERO)).isTrue();
            var list = reader.observationsFuture();
            assertThat(list.isDone()).isTrue();
            assertThat(verifyNotNull(Futures.getDone(list)).get(0)).isSameAs(snapshot);
        }
    }

    /** Exercise both a preinstalled aggregate listener and a list requested after publication. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void snapshotErrorsStayOutOfAggregateDiagnostics(boolean requestedEarly) throws Exception {
        AtomicInteger renders = new AtomicInteger();
        Error failure = new AssertionError("private snapshot detail") {
            @Override
            public String toString() {
                renders.incrementAndGet();
                return super.toString();
            }
        };
        SettableFuture<Void> publication = SettableFuture.create();
        TaskObservation<Integer> observation = TaskObservation.of(
                () -> {
                    throw failure;
                },
                publication);
        TaskBatch<Integer> batch = batch(observation, Duration.ZERO);
        if (requestedEarly) {
            assertThat(batch.observationsFuture().isDone()).isFalse();
        }

        try (var log = new FailureLog(
                TaskObservation.class, Class.forName("com.google.common.util.concurrent.AggregateFuture"))) {
            whileLocked(failure, () -> {
                publication.set(null);
                var aggregate = batch.observationsFuture();
                assertThat(aggregate.isDone()).isTrue();
                assertThat(assertThrows(ExecutionException.class, () -> aggregate.get(1, TimeUnit.SECONDS))
                                .getCause())
                        .isSameAs(failure);
                assertThat(assertThrows(ExecutionException.class, () -> Futures.getDone(observation.view()))
                                .getCause())
                        .isSameAs(failure);
                var frozen = assertThrows(AssertionError.class, batch::finish);
                assertThat(verifyNotNull(frozen.getCause()).getCause()).isSameAs(failure);
                return null;
            });
            assertThat(renders).hasValue(0);
            assertThat(log.messages())
                    .containsExactly("a task observation snapshot could not be built with "
                            + failure.getClass().getName());
        }
    }

    /** Observation construction failures remain visible even when the barrier was already terminal. */
    @Test
    void failedObservationsStillFailFreezing() {
        TaskObservation<Integer> observation = TaskObservation.of(
                () -> {
                    throw new IllegalStateException("broken observation");
                },
                Futures.immediateVoidFuture());
        TaskBatch<Integer> batch = batch(observation, Duration.ZERO);
        assertThatThrownBy(batch::finish).isInstanceOf(AssertionError.class).hasRootCauseMessage("broken observation");
    }

    /** Creates an observation controlled independently from the already-successful execution future. */
    private static TaskBatch<Integer> batch(
            ListenableFuture<?> publication, Duration grace, TaskExitObservation<Integer> snapshot) {
        return batch(TaskObservation.of(() -> snapshot, publication), grace);
    }

    /** Installs a controlled observation on a real attributed task view before running its execution. */
    private static TaskBatch<Integer> batch(TaskObservation<Integer> observation, Duration grace) {
        return PreparedStates.observedBatch(observation, grace, BindingLifetime.DEFAULT);
    }

    /** A successful record with distinct times makes publication and freezing assertions concrete. */
    private static TaskExitObservation<Integer> snapshot() {
        return TaskExitObservation.snapshot("observed", null, 0, 1, 2, 3, TaskTermination.success(7), 7, null);
    }
}
