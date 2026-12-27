package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.Test;

/** Contract tests for {@link TaskBatch} reporting. */
public class TaskBatchResultTest {

    @Test
    public void report_classifiesMixedTerminalStatesAndSelectsFirstFailureByListOrder() {
        CancellationToken token = new CancellationToken();
        RuntimeException firstFailure = new RuntimeException("first failure");
        RuntimeException secondFailure = new RuntimeException("second failure");
        TaskBatch<String> batch = TaskBatch.of(Arrays.asList(
                task(token, Futures.immediateCancelledFuture()),
                task(token, Futures.immediateFailedFuture(firstFailure)),
                task(token, Futures.immediateFuture("ok")),
                task(token, Futures.immediateFailedFuture(secondFailure))));

        TaskBatch.BatchReport report = batch.report();

        assertThat(report.terminationCounts())
                .containsEntry(TaskTermination.Kind.SUCCESS, 1)
                .containsEntry(TaskTermination.Kind.FAILED, 2)
                .containsEntry(TaskTermination.Kind.CANCELLED, 1)
                .hasSize(3);
        assertThat(report.pending()).isZero();
        assertThat(report.firstException()).isSameAs(firstFailure);
        assertThat(batch.reportString()).isEqualTo("SUCCESS:1,FAILED:2,CANCELLED:1 | firstException=first failure");
    }

    @Test
    public void report_isSnapshotAndReflectsLaterCompletionOnlyInNewReport() {
        CancellationToken token = new CancellationToken();
        SettableFuture<String> pending = SettableFuture.create();
        TaskBatch<String> batch =
                TaskBatch.of(Arrays.asList(task(token, pending), task(token, Futures.immediateFuture("already done"))));

        TaskBatch.BatchReport beforeCompletion = batch.report();
        assertThat(batch.reportString()).isEqualTo("SUCCESS:1,PENDING:1");
        pending.set("now done");
        TaskBatch.BatchReport afterCompletion = batch.report();

        assertThat(beforeCompletion.terminationCounts())
                .containsOnlyKeys(TaskTermination.Kind.SUCCESS)
                .containsEntry(TaskTermination.Kind.SUCCESS, 1);
        assertThat(beforeCompletion.pending()).isEqualTo(1);
        assertThat(afterCompletion.terminationCounts())
                .containsOnlyKeys(TaskTermination.Kind.SUCCESS)
                .containsEntry(TaskTermination.Kind.SUCCESS, 2);
        assertThat(afterCompletion.pending()).isZero();
    }

    @Test
    public void report_emptyBatchHasNoStatesOrException() {
        TaskBatch<String> batch = TaskBatch.of(Collections.<TaskFuture<String>>emptyList());

        assertThat(batch.report().terminationCounts()).isEmpty();
        assertThat(batch.report().pending()).isZero();
        assertThat(batch.report().firstException()).isNull();
        assertThat(batch.reportString()).isEmpty();
    }

    @Test
    public void report_deliversEveryElementAsATaskFutureInInputOrder() {
        CancellationToken token = new CancellationToken();
        TaskFuture<String> first = task(token, Futures.immediateFuture("ok"));
        TaskFuture<String> second = task(token, Futures.immediateCancelledFuture());
        TaskBatch<String> batch = TaskBatch.of(Arrays.asList(first, second));

        assertThat(batch.results()).containsExactly(first, second);
    }

    @Test
    public void batchReport_toStringIncludesCountsAndTheFirstExceptionsTypeOnly() {
        RuntimeException failure = new RuntimeException("boom");
        TaskBatch.BatchReport report =
                new TaskBatch.BatchReport(Collections.singletonMap(TaskTermination.Kind.FAILED, 1), 0, failure);

        // The message stays out of the diagnostic: it can carry credentials, and the throwable's
        // own rendering may throw.
        assertThat(report.toString())
                .isEqualTo(
                        "BatchReport{terminationCounts={FAILED=1}, pending=0, firstException=java.lang.RuntimeException}");
    }

    @Test
    @SuppressWarnings("DoNotCall") // asserts the runtime guard behind the immutable type
    public void results_areSnapshotIntoAnImmutableList() {
        CancellationToken token = new CancellationToken();
        List<TaskFuture<String>> mutable =
                new ArrayList<>(Collections.singletonList(task(token, Futures.immediateFuture("ok"))));
        TaskBatch<String> batch = TaskBatch.of(mutable);

        mutable.clear();

        assertThat(batch.results()).hasSize(1);
        assertThatThrownBy(() -> batch.results().add(task(token, Futures.immediateFuture("late"))))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    @SuppressWarnings("DoNotCall") // asserts the runtime guard behind the immutable type
    public void batchReport_defensivelyCopiesAndExposesUnmodifiableTerminationCounts() {
        Map<TaskTermination.Kind, Integer> source = new EnumMap<>(TaskTermination.Kind.class);
        source.put(TaskTermination.Kind.SUCCESS, 1);
        TaskBatch.BatchReport report = new TaskBatch.BatchReport(source, 0, null);

        source.put(TaskTermination.Kind.FAILED, 1);

        assertThat(report.terminationCounts())
                .containsOnlyKeys(TaskTermination.Kind.SUCCESS)
                .containsEntry(TaskTermination.Kind.SUCCESS, 1);
        assertThatThrownBy(() -> report.terminationCounts().put(TaskTermination.Kind.CANCELLED, 1))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @SuppressWarnings("NullAway")
    @Test
    public void batchReport_rejectsNullTerminationCounts() {
        RuntimeException failure = new RuntimeException("failure");

        assertThatThrownBy(() -> new TaskBatch.BatchReport(null, 0, failure)).isInstanceOf(NullPointerException.class);
    }

    @Test
    public void valuesOrThrow_returnsValuesInInputOrder() throws Exception {
        CancellationToken token = new CancellationToken();
        TaskBatch<String> batch = TaskBatch.of(
                Arrays.asList(task(token, Futures.immediateFuture("a")), task(token, Futures.immediateFuture("b"))));

        assertThat(batch.valuesOrThrow()).containsExactly("a", "b");
    }

    @Test
    public void valuesOrThrow_propagatesFailureAndCancellation() {
        CancellationToken token = new CancellationToken();
        RuntimeException failure = new RuntimeException("boom");
        TaskBatch<String> failed = TaskBatch.of(Arrays.asList(
                task(token, Futures.immediateFuture("ok")), task(token, Futures.immediateFailedFuture(failure))));
        assertThatThrownBy(failed::valuesOrThrow)
                .isInstanceOf(ExecutionException.class)
                .hasCause(failure);

        TaskBatch<String> cancelled =
                TaskBatch.of(Collections.singletonList(task(token, Futures.immediateCancelledFuture())));
        assertThatThrownBy(cancelled::valuesOrThrow).isInstanceOf(CancellationException.class);
    }

    @Test
    public void valuesOrThrow_prefersRecordedFailureWhenFailFastCancelledSiblings() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("worker"), executor)
                .defaultPar(ParId.of("worker"))
                .build();
        try {
            Par par = runtime.par(ParId.of("worker"));
            List<Integer> input = Arrays.asList(0, 1, 2, 3, 4, 5);
            TaskBatch<Integer> batch = par.submitBatch(
                    input,
                    value -> {
                        if (value == 5) {
                            throw new IllegalStateException("recorded failure");
                        }
                        try {
                            Thread.sleep(300);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        return value;
                    },
                    BatchOptions.timeout("failure", Duration.ofSeconds(5)).parallelism(input.size()));

            assertThatThrownBy(batch::valuesOrThrow)
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IllegalStateException.class)
                    .hasRootCauseMessage("recorded failure");
            TaskBatchResult<Integer> frozen = batch.finish();
            assertThat(frozen.termination().kind()).isEqualTo(ScopeTermination.Kind.FAILED);
            assertThat(frozen.termination().failure()).hasMessage("recorded failure");
        } finally {
            runtime.close();
            executor.shutdownNow();
        }
    }

    @Test
    public void valuesOrThrow_prefersRecordedSubmissionFailureOnCancelledElement() {
        CancellationToken token = new CancellationToken();
        ExecutionPhaseHintFuture<String> prepared = ExecutionPhaseHintFuture.create(() -> "unreachable");
        Task<String> element = Task.of("batch", token, prepared);
        assertThat(prepared.claimSubmissionFailure(new IllegalStateException("recorded submission failure")))
                .isTrue();
        assertThat(prepared.cancel(true)).isTrue();

        TaskBatch<String> batch = TaskBatch.of(Collections.singletonList(element));

        assertThatThrownBy(batch::valuesOrThrow)
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(SubmissionException.class)
                .hasRootCauseMessage("recorded submission failure");
    }

    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor();

    @Test
    public void report_attributesCancelledElementsToBatchDeadlineTimeout() {
        CancellationToken token = new CancellationToken();
        token.timeoutCancel();
        TaskBatch<String> batch = TaskBatch.of(Arrays.asList(
                task(token, Futures.<String>immediateCancelledFuture()),
                task(token, Futures.<String>immediateCancelledFuture())));

        assertThat(batch.report().terminationCounts())
                .containsOnlyKeys(TaskTermination.Kind.CANCELLED)
                .containsEntry(TaskTermination.Kind.CANCELLED, 2);
    }

    @Test
    public void report_attributesCancelledSiblingsToFailFast() {
        CancellationToken token = new CancellationToken();
        Task<String> failed = task(token, Futures.immediateFailedFuture(new RuntimeException("boom")));
        Task<String> sibling = task(token, Futures.<String>immediateCancelledFuture());
        ListenableFuture<?> aggregate =
                ScopeJoin.bind(token, Arrays.asList(failed, sibling), Futures.immediateVoidFuture(), TIMER);

        TaskBatch<String> batch = TaskBatch.of(Arrays.asList(failed, sibling));

        assertThat(token.state()).isEqualTo(CancellationToken.State.FAIL_FAST);
        assertThat(batch.report().terminationCounts())
                .containsEntry(TaskTermination.Kind.FAILED, 1)
                .containsEntry(TaskTermination.Kind.CANCELLED, 1)
                .hasSize(2);
        assertThat(batch.report().firstException()).hasMessage("boom");
        assertThat(aggregate).isDone();
        if (!aggregate.isCancelled()) {
            Futures.getUnchecked(aggregate);
        }
    }

    @Test
    public void terminationPrefersTheFailureOverAReplayOfFailFastCancellation() {
        CancellationToken token = new CancellationToken();
        token.failFastCancel();
        Task<String> cancelled = Task.of("batch", token, Futures.<String>immediateCancelledFuture());
        IllegalStateException boom = new IllegalStateException("boom");
        Task<String> failed = Task.of("batch", token, Futures.immediateFailedFuture(boom));

        TaskBatchResult<String> result =
                TaskBatch.of(Arrays.asList(cancelled, failed)).finish();

        assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.FAILED);
        assertThat(result.termination().failure()).isSameAs(boom);
        assertThat(result.termination().failedTask()).isNull();
    }

    @Test
    public void finish_attributesADirectCallerCancellationWithoutARecordedPrimaryToTheCaller() {
        CancellationToken token = new CancellationToken();
        TaskBatch<String> batch = TaskBatch.of(
                ExecutionExitTracker.empty(),
                Futures.immediateVoidFuture(),
                Collections.singletonList(task(token, Futures.immediateFuture("ok"))),
                token,
                null);
        token.cancelFromCaller();

        TaskBatchResult<String> result = batch.finish();

        // Every element succeeded, so no element names the termination; the batch is still
        // attributed to the caller's own cancellation, not to a success derived from the results.
        assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
        assertThat(verifyNotNull(result.termination().cancellationReason()).kind())
                .isEqualTo(CancellationReason.Kind.CANCELLED_BY_CALLER);
        assertThat(verifyNotNull(result.termination().cancellationReason()).source())
                .isEqualTo("batch");
    }

    @Test
    public void finish_overridesARecordedElementCancellationWithTheCallerAttribution() {
        CancellationToken token = new CancellationToken();
        // Cancel first: the element pins its settle attribution through the already-committed
        // token, which records CANCELLED_BY_PARENT_SCOPE rather than the caller attribution.
        token.cancelFromCaller();
        TaskBatch<String> batch = TaskBatch.of(
                ExecutionExitTracker.empty(),
                Futures.immediateVoidFuture(),
                Collections.singletonList(task(token, Futures.<String>immediateCancelledFuture())),
                token,
                null);

        TaskBatchResult<String> result = batch.finish();

        assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
        assertThat(verifyNotNull(result.termination().cancellationReason()).kind())
                .isEqualTo(CancellationReason.Kind.CANCELLED_BY_CALLER);
    }

    @Test
    public void finish_keepsTheFrameworkCancellationPrimaryWhenTheCallerDidNotCommit() {
        CancellationToken deadline = new CancellationToken();
        deadline.timeoutCancel();
        TaskBatchResult<String> deadlineResult = TaskBatch.of(
                        ExecutionExitTracker.empty(),
                        Futures.immediateVoidFuture(),
                        Collections.singletonList(task(deadline, Futures.<String>immediateCancelledFuture())),
                        deadline,
                        null)
                .finish();

        CancellationToken failFast = new CancellationToken();
        failFast.failFastCancel();
        // The later caller cancel loses the first-wins commit, so this is not a caller cancellation.
        failFast.cancelFromCaller();
        TaskBatchResult<String> failFastResult = TaskBatch.of(
                        ExecutionExitTracker.empty(),
                        Futures.immediateVoidFuture(),
                        Collections.singletonList(task(failFast, Futures.<String>immediateCancelledFuture())),
                        failFast,
                        null)
                .finish();

        assertThat(verifyNotNull(deadlineResult.termination().cancellationReason())
                        .kind())
                .isEqualTo(CancellationReason.Kind.DEADLINE_EXCEEDED);
        assertThat(verifyNotNull(failFastResult.termination().cancellationReason())
                        .kind())
                .isEqualTo(CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
    }

    @Test
    public void report_attributesCancellationOfWholeBatchToGroupCancelled() {
        CancellationToken token = new CancellationToken();
        token.cancel();
        TaskBatch<String> batch =
                TaskBatch.of(Collections.singletonList(task(token, Futures.<String>immediateCancelledFuture())));

        assertThat(batch.report().terminationCounts())
                .containsOnlyKeys(TaskTermination.Kind.CANCELLED)
                .containsEntry(TaskTermination.Kind.CANCELLED, 1);
    }

    @Test
    public void report_attributesPropagatedCancellationToItsOrigin() {
        CancellationToken timedOutParent = new CancellationToken();
        CancellationToken propagatedTimeout = new CancellationToken(timedOutParent);
        CancellationToken cancelledParent = new CancellationToken();
        CancellationToken propagatedCancel = new CancellationToken(cancelledParent);
        timedOutParent.timeoutCancel();
        cancelledParent.cancel();

        assertThat(propagatedTimeout.state()).isEqualTo(CancellationToken.State.PROPAGATED_CANCELLED);
        assertThat(propagatedCancel.state()).isEqualTo(CancellationToken.State.PROPAGATED_CANCELLED);
        assertThat(TaskBatch.of(Collections.singletonList(
                                task(propagatedTimeout, Futures.<String>immediateCancelledFuture())))
                        .report()
                        .terminationCounts())
                .containsOnlyKeys(TaskTermination.Kind.CANCELLED);
        assertThat(TaskBatch.of(Collections.singletonList(
                                task(propagatedCancel, Futures.<String>immediateCancelledFuture())))
                        .report()
                        .terminationCounts())
                .containsOnlyKeys(TaskTermination.Kind.CANCELLED);
    }

    @Test
    public void report_keepsDirectCancellationAsMemberCancelledWhenNoFrameworkPathCommitted() {
        CancellationToken token = new CancellationToken();
        TaskBatch<String> batch =
                TaskBatch.of(Collections.singletonList(task(token, Futures.<String>immediateCancelledFuture())));

        assertThat(token.state()).isEqualTo(CancellationToken.State.RUNNING);
        assertThat(batch.report().terminationCounts())
                .containsOnlyKeys(TaskTermination.Kind.CANCELLED)
                .containsEntry(TaskTermination.Kind.CANCELLED, 1);
    }

    @Test
    public void report_attributesCancellationSignalFailuresThroughTheBatchToken() {
        CancellationToken token = new CancellationToken();
        token.timeoutCancel();
        // A checkpoint or interrupt can make the element future fail before the cascade cancel
        // lands on it; such failures are attributed through the token, not as user failures.
        Task<String> checkpointFailure =
                task(token, Futures.immediateFailedFuture(new LeanCancellationException("cancel during running")));
        Task<String> interrupted = task(token, Futures.immediateFailedFuture(new InterruptedException("interrupted")));
        TaskBatch<String> batch = TaskBatch.of(Arrays.asList(checkpointFailure, interrupted));

        assertThat(batch.report().terminationCounts())
                .containsOnlyKeys(TaskTermination.Kind.CANCELLED)
                .containsEntry(TaskTermination.Kind.CANCELLED, 2);
        assertThat(batch.report().firstException()).isNull();
    }

    @Test
    public void report_keepsSpontaneousCancellationSignalAsUserFailureWhenTokenUncommitted() {
        CancellationToken token = new CancellationToken();
        TaskBatch<String> batch = TaskBatch.of(Collections.singletonList(
                task(token, Futures.immediateFailedFuture(new LeanCancellationException("spontaneous")))));

        assertThat(token.state()).isEqualTo(CancellationToken.State.RUNNING);
        assertThat(batch.report().terminationCounts())
                .containsOnlyKeys(TaskTermination.Kind.FAILED)
                .containsEntry(TaskTermination.Kind.FAILED, 1);
    }

    private static <T> Task<T> task(CancellationToken token, ListenableFuture<T> delegate) {
        return Task.of("batch", token, delegate);
    }
}
