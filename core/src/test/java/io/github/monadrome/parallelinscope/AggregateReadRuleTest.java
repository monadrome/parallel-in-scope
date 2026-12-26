package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;

import com.google.common.util.concurrent.SettableFuture;
import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Batch, combined-batch, and group aggregate reads select failures before cancellations.
 * Each {@code orThrow()} rethrows an unchecked failure as-is, wraps a checked failure in
 * CompletionException, and throws CancellationException when the read selects cancellation.
 */
// JUnit-style: the fields are assigned in @BeforeEach, not in a constructor.
@SuppressWarnings("NullAway.Init")
class AggregateReadRuleTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private ExecutorService executor;
    private ParRuntime runtime;
    private Par par;

    @BeforeEach
    void setUp() {
        executor = Executors.newFixedThreadPool(4);
        runtime = ParRuntime.builder().register(ParId.of("io"), executor).build();
        par = runtime.par(ParId.of("io"));
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        runtime.close();
        executor.shutdownNow();
        assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void combinedTerminalReadReportsTheElementFailureNotTheCombineCancellation() {
        IllegalStateException priceUnavailable = new IllegalStateException("price unavailable");

        BatchCombinedResult<Integer, Integer> run = par.batch("prices", TIMEOUT)
                .map(Arrays.asList(1, 2, 3), value -> {
                    if (value == 2) {
                        throw priceUnavailable;
                    }
                    return value;
                })
                .combine(par, values -> 0)
                .runAll();

        TerminationAssertions.assertCancelled(
                run.terminalResult().termination(), CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
        assertThatThrownBy(run::terminalValueOrThrow).isSameAs(priceUnavailable);
        assertThatThrownBy(run::orThrow).isSameAs(priceUnavailable);
    }

    @Test
    void combinedReadRethrowsAnUncheckedCombineFailureAsIs() {
        IllegalArgumentException combineFailure = new IllegalArgumentException("bad summary");

        BatchCombinedResult<Integer, Integer> run = par.batch("prices", TIMEOUT)
                .map(Arrays.asList(1, 2), value -> value)
                .<Integer>combine(par, values -> {
                    throw combineFailure;
                })
                .runAll();

        assertThatThrownBy(run::terminalValueOrThrow).isSameAs(combineFailure);
    }

    @Test
    void checkedFailuresArriveAsCompletionExceptionOnBatchCombineAndGroupAlike() {
        IOException elementFailure = new IOException("element io");
        IOException combineFailure = new IOException("combine io");

        TaskBatchResult<Integer> batch = par.batch("b", TIMEOUT)
                .map(Arrays.asList(1, 2), value -> {
                    if (value == 1) {
                        return sneakyThrow(elementFailure);
                    }
                    return value;
                })
                .runAll();
        BatchCombinedResult<Integer, Integer> combined = par.batch("c", TIMEOUT)
                .map(Arrays.asList(1, 2), value -> value)
                .<Integer>combine(par, values -> {
                    throw combineFailure;
                })
                .runAll();
        TaskGroupResult<?> group = runtime.group("g", TIMEOUT)
                .par(TaskKey.<Integer>named("member"), par, () -> {
                    throw combineFailure;
                })
                .runAll();

        assertThatThrownBy(batch::valuesOrThrow)
                .isInstanceOf(CompletionException.class)
                .hasCauseReference(elementFailure)
                .hasMessage("batch 'b' failed at element 0");
        assertThatThrownBy(combined::terminalValueOrThrow)
                .isInstanceOf(CompletionException.class)
                .hasCauseReference(combineFailure)
                .hasMessage("batch 'c' failed in its combine");
        assertThatThrownBy(group::orThrow)
                .isInstanceOf(CompletionException.class)
                .hasCauseReference(combineFailure);
    }

    @Test
    void batchSelectsTheFirstRecordedFailureInInputOrder() {
        IllegalStateException first = new IllegalStateException("first");
        CountDownLatch neverReleased = new CountDownLatch(1);

        TaskBatchResult<Integer> batch = par.batch("prices", TIMEOUT)
                .map(Arrays.asList(0, 1, 2), value -> {
                    if (value == 1) {
                        throw first;
                    }
                    Checkpoints.checkAwait(neverReleased);
                    return value;
                })
                .runAll();

        assertThatThrownBy(batch::valuesOrThrow).isSameAs(first);
        assertThatThrownBy(batch::orThrow).isSameAs(first);
        assertThat(batch.failedTaskResult()).containsSame(batch.results().get(1));
        assertThat(batch.terminationKindCounts())
                .containsEntry(TaskTermination.Kind.FAILED, 1)
                .containsEntry(TaskTermination.Kind.CANCELLED, 2);
        assertThat(batch.reportString()).contains("FAILED:1", "firstException=first");
    }

    @Test
    void aDeadlineWithoutRecordedFailureThrowsCancellation() {
        CountDownLatch neverReleased = new CountDownLatch(1);

        TaskBatchResult<Integer> batch = par.batch("slow", Duration.ofMillis(50))
                .map(Arrays.asList(1, 2), value -> {
                    Checkpoints.checkAwait(neverReleased);
                    return value;
                })
                .runAll();

        assertThat(batch.failedTaskResult()).isEmpty();
        assertThatThrownBy(batch::valuesOrThrow).isInstanceOf(CancellationException.class);
        assertThat(batch.terminationKindCounts()).containsEntry(TaskTermination.Kind.CANCELLED, 2);
    }

    @Test
    void successfulReadsReturnTheResultAndValuesIncludingNull() {
        TaskBatchResult<@Nullable Integer> batch = par.batch("ok", TIMEOUT)
                .<Integer, @Nullable Integer>map(Arrays.asList(1, 2), value -> value == 2 ? null : value)
                .runAll();
        BatchCombinedResult<Integer, Integer> combined = par.batch("sum", TIMEOUT)
                .map(Arrays.asList(1, 2), value -> value)
                .combine(
                        par,
                        values -> Objects.requireNonNull(values).stream()
                                .mapToInt(Integer::intValue)
                                .sum())
                .runAll();

        assertThat(batch.orThrow()).isSameAs(batch);
        assertThat(batch.valuesOrThrow()).containsExactly(1, null);
        assertThat(batch.failedTaskResult()).isEmpty();
        assertThat(combined.orThrow()).isSameAs(combined);
        assertThat(combined.terminalValueOrThrow()).isEqualTo(3);
    }

    @Test
    void aNestedBatchReadNeedsNoCheckedExceptionHandlingInsideAnElement() {
        List<List<@Nullable Integer>> pages = par.batch("pages", TIMEOUT)
                .<List<Integer>, List<@Nullable Integer>>map(
                        Arrays.asList(Arrays.asList(1, 2), Arrays.asList(3)),
                        page -> par.batch("page", TIMEOUT)
                                .map(page, value -> value * 10)
                                .runAll()
                                .valuesOrThrow())
                .runAll()
                .valuesOrThrow();

        assertThat(pages).containsExactly(Arrays.asList(10, 20), Arrays.asList(30));
    }

    @Test
    void anErrorIsRethrownAsIsNotWrapped() {
        AssertionError broken = new AssertionError("broken invariant");

        TaskBatchResult<Integer> batch = par.batch("errors", TIMEOUT)
                .<Integer, Integer>map(Arrays.asList(1, 2), value -> {
                    throw broken;
                })
                .runAll();

        assertThatThrownBy(batch::valuesOrThrow).isSameAs(broken);
    }

    @Test
    void aCombineCancelledAfterSuccessfulElementsThrowsCancellation() {
        CountDownLatch neverReleased = new CountDownLatch(1);

        BatchCombinedResult<Integer, Integer> run = par.batch("slow-combine", Duration.ofMillis(100))
                .map(Arrays.asList(1, 2), value -> value)
                .combine(par, values -> {
                    Checkpoints.checkAwait(neverReleased);
                    return 0;
                })
                .runAll();

        assertThat(run.batchResult().terminationKindCounts()).containsEntry(TaskTermination.Kind.SUCCESS, 2);
        TerminationAssertions.assertCancelled(
                run.terminalResult().termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
        assertThatThrownBy(run::terminalValueOrThrow).isInstanceOf(CancellationException.class);
    }

    @Test
    void requestCancellationInsideTheCombineKeepsTheSuccessfulElementCounts() {
        SettableFuture<Void> disconnect = SettableFuture.create();
        BatchCombinedResult<Integer, Integer> run = par.batch("request", TIMEOUT)
                .cancelOn(disconnect)
                .map(Arrays.asList(1, 2), value -> value)
                .combine(par, values -> {
                    disconnect.set(null);
                    Checkpoints.checkpoint();
                    return values.size();
                })
                .runAll();

        TaskBatchResult<Integer> batch = run.batchResult();
        TerminationAssertions.assertScopeCancelled(batch.termination(), CancellationReason.Kind.CANCELLED_BY_CALLER);
        assertThat(batch.orThrow()).isSameAs(batch);
        assertThat(batch.valuesOrThrow()).containsExactly(1, 2);
        assertThat(batch.terminationKindCounts())
                .containsOnlyKeys(TaskTermination.Kind.SUCCESS)
                .containsEntry(TaskTermination.Kind.SUCCESS, 2);
        assertThat(batch.failedTaskResult()).isEmpty();
        TerminationAssertions.assertCancelled(
                run.terminalResult().termination(), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        assertThatThrownBy(run::orThrow).isSameAs(run.terminalResult().throwable());
    }

    @Test
    void aCancellationShapedResultWithoutACancellationCauseIsWrappedWithTheBatchName() {
        IllegalStateException detail = new IllegalStateException("detail");
        TaskBatchResult<Integer> batch = new TaskBatchResult<>(
                "manual",
                Arrays.asList(
                        ImmediateResult.succeeded(1),
                        ImmediateResult.cancelled(CancellationReason.deadlineExceeded(), detail)),
                Arrays.asList(null, null),
                Collections.emptyMap());

        assertThat(batch.batchName()).isEqualTo("manual");
        assertThatThrownBy(batch::orThrow)
                .isInstanceOf(CancellationException.class)
                .hasMessage("batch 'manual' element ended with DEADLINE_EXCEEDED")
                .hasCauseReference(detail);
        assertThatThrownBy(batch::valuesOrThrow)
                .isInstanceOf(CancellationException.class)
                .hasMessage("batch 'manual' element ended with DEADLINE_EXCEEDED")
                .hasCauseReference(detail);
    }

    @Test
    void selectionFollowsInputOrderAcrossDistinctRecordedFailures() {
        IllegalStateException userFailure = new IllegalStateException("user");
        SubmissionException submissionFailure =
                new SubmissionException(new java.util.concurrent.RejectedExecutionException("submission"));
        CancellationException cancelled = new CancellationException("cancelled");

        TaskBatchResult<Integer> userFirst = manual(
                ImmediateResult.succeeded(1),
                ImmediateResult.cancelled(CancellationReason.abortedByFailFast(), cancelled),
                ImmediateResult.failed(FailureCause.userCodeFailure(userFailure)),
                ImmediateResult.failed(FailureCause.submissionRejected(submissionFailure)));
        TaskBatchResult<Integer> submissionFirst = manual(
                ImmediateResult.failed(FailureCause.submissionRejected(submissionFailure)),
                ImmediateResult.failed(FailureCause.userCodeFailure(userFailure)));

        assertThatThrownBy(userFirst::orThrow).isSameAs(userFailure);
        assertThatThrownBy(userFirst::valuesOrThrow).isSameAs(userFailure);
        assertThat(userFirst.failedTaskResult())
                .containsSame(userFirst.results().get(2));
        assertThatThrownBy(submissionFirst::orThrow).isSameAs(submissionFailure);
        assertThatThrownBy(submissionFirst::valuesOrThrow).isSameAs(submissionFailure);
        assertThat(submissionFirst.failedTaskResult())
                .containsSame(submissionFirst.results().get(0));
    }

    @Test
    void anAllCancelledBatchThrowsItsFirstElementsCancellation() {
        CancellationException first = new CancellationException("first");
        TaskBatchResult<Integer> batch = manual(
                ImmediateResult.cancelled(CancellationReason.cancelledByParentScope(), first),
                ImmediateResult.cancelled(CancellationReason.abortedByFailFast(), new CancellationException("second")));

        assertThat(batch.failedTaskResult()).isEmpty();
        assertThatThrownBy(batch::valuesOrThrow).isSameAs(first);
    }

    @Test
    void interruptedReadsKeepFailurePriorityAndTheFirstCancellationAfterSuccessfulValues() {
        CancellationException first = new CancellationException("first");
        IOException failure = new IOException("failed after cancellation");
        TaskBatchResult<Integer> cancelled = manual(
                ImmediateResult.succeeded(null),
                ImmediateResult.cancelled(CancellationReason.deadlineExceeded(), first),
                ImmediateResult.succeeded(3),
                ImmediateResult.cancelled(CancellationReason.abortedByFailFast(), new CancellationException("second")));
        TaskBatchResult<Integer> failed = manual(
                ImmediateResult.succeeded(1),
                ImmediateResult.cancelled(CancellationReason.deadlineExceeded(), first),
                ImmediateResult.failed(FailureCause.userCodeFailure(failure)));

        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(cancelled::valuesOrThrow).isSameAs(first);
            assertThatThrownBy(cancelled::orThrow).isSameAs(first);
            assertThatThrownBy(failed::valuesOrThrow)
                    .isInstanceOf(CompletionException.class)
                    .hasCauseReference(failure)
                    .hasMessage("batch 'manual' failed at element 2");
            assertThatThrownBy(failed::orThrow)
                    .isInstanceOf(CompletionException.class)
                    .hasCauseReference(failure)
                    .hasMessage("batch 'manual' failed at element 2");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void groupCountsIncludeTheSkippedOrFailedTerminalAlongsideItsMembers() {
        TaskKey<Integer> item = TaskKey.named("item");
        TaskKey<Integer> summary = TaskKey.named("summary");
        IllegalStateException failure = new IllegalStateException("unavailable");

        TaskGroupResult<Integer> skipped = runtime.group("skipped", TIMEOUT)
                .joinPolicy(JoinPolicy.AWAIT_ALL)
                .par(item, par, () -> 1)
                .par(TaskKey.<Integer>named("missing"), par, () -> {
                    throw failure;
                })
                .combine(summary, par, values -> 0)
                .runAll();
        assertThat(skipped.terminationKindCounts())
                .containsEntry(TaskTermination.Kind.SUCCESS, 1)
                .containsEntry(TaskTermination.Kind.FAILED, 1)
                .containsEntry(TaskTermination.Kind.CANCELLED, 1);
        assertThat(skipped.failedTaskResult()).contains(skipped.resultOf("missing"));

        TaskGroupResult<Integer> failed = runtime.group("failed", TIMEOUT)
                .par(item, par, () -> 1)
                .combine(summary, par, values -> {
                    throw failure;
                })
                .runAll();
        assertThat(failed.terminationKindCounts())
                .hasSize(2)
                .containsEntry(TaskTermination.Kind.SUCCESS, 1)
                .containsEntry(TaskTermination.Kind.FAILED, 1);
        assertThat(failed.failedTaskResult()).contains(failed.resultOf(summary));
        assertThatThrownBy(failed::orThrow).isSameAs(failure);
    }

    @Test
    void mixedCountsKeepKindOrderWhenCancellationComesFirst() {
        ImmediateResult<Integer> cancelled =
                ImmediateResult.cancelled(CancellationReason.deadlineExceeded(), new CancellationException());
        TaskBatchResult<Integer> batch = manual(
                cancelled,
                ImmediateResult.failed(FailureCause.userCodeFailure(new IOException("failed"))),
                ImmediateResult.succeeded(1),
                cancelled,
                ImmediateResult.succeeded(null),
                ImmediateResult.succeeded(3));

        assertThat(batch.terminationKindCounts())
                .containsExactly(
                        entry(TaskTermination.Kind.SUCCESS, 3),
                        entry(TaskTermination.Kind.FAILED, 1),
                        entry(TaskTermination.Kind.CANCELLED, 2));
    }

    @Test
    void anEmptyBatchSucceedsWithNoCountsAndNoFailure() {
        TaskBatchResult<Integer> empty = manual();

        assertThat(empty.orThrow()).isSameAs(empty);
        assertThat(empty.valuesOrThrow()).isEmpty();
        assertThat(empty.terminationKindCounts()).isEmpty();
        assertThat(empty.failedTaskResult()).isEmpty();
        assertThat(empty.reportString()).isEmpty();
    }

    @SafeVarargs
    private static TaskBatchResult<Integer> manual(ImmediateResult<Integer>... results) {
        return new TaskBatchResult<>(
                "manual", Arrays.asList(results), Collections.nCopies(results.length, null), Collections.emptyMap());
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> Integer sneakyThrow(Throwable failure) throws T {
        throw (T) failure;
    }
}
