package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.base.Verify;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;

/** Direct factories, branch payload accessors, and projections. */
class ScopeTerminationTest {

    @Test
    void successHasNoFailureOrCancellationPayload() {
        ScopeTermination termination = ScopeTermination.succeeded();

        assertThat(termination.kind()).isEqualTo(ScopeTermination.Kind.SUCCESS);
        assertThat(termination.successful()).isTrue();
        assertThat(termination.failureCause()).isNull();
        assertThat(termination.cancellationReason()).isNull();
        assertThat(termination.failure()).isNull();
        assertThat(termination.failedTask()).isNull();
    }

    @Test
    void succeededReusesASingleSharedInstance() {
        assertThat(ScopeTermination.succeeded()).isSameAs(ScopeTermination.succeeded());
    }

    @Test
    void failureKeepsTheOriginalThrowableByIdentityAndTheFailedTask() {
        IllegalStateException original = new IllegalStateException("boom");

        ScopeTermination termination = ScopeTermination.failed(FailureCause.userCodeFailure(original), "member");

        assertThat(termination.kind()).isEqualTo(ScopeTermination.Kind.FAILED);
        assertThat(termination.successful()).isFalse();
        assertThat(termination.cancellationReason()).isNull();
        assertThat(Verify.verifyNotNull(termination.failureCause()).kind())
                .isEqualTo(FailureCause.Kind.USER_CODE_FAILURE);
        assertThat(termination.failure()).isSameAs(original);
        assertThat(termination.failedTask()).isEqualTo("member");
    }

    @Test
    void failureAcceptsAnAbsentTaskIdentity() {
        ScopeTermination termination =
                ScopeTermination.failed(FailureCause.submissionRejected(new IllegalStateException("rejected")), null);

        assertThat(termination.failedTask()).isNull();
        assertThat(Verify.verifyNotNull(termination.failureCause()).submissionRejected())
                .isTrue();
    }

    @Test
    void cancellationExposesOnlyItsReason() {
        CancellationReason reason = CancellationReason.deadlineExceeded("group");

        ScopeTermination termination = ScopeTermination.cancelled(reason);

        assertThat(termination.kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
        assertThat(termination.successful()).isFalse();
        assertThat(termination.cancellationReason()).isSameAs(reason);
        assertThat(termination.failureCause()).isNull();
        assertThat(termination.failure()).isNull();
        assertThat(termination.failedTask()).isNull();
    }

    @Test
    @SuppressWarnings("NullAway")
    void factoriesRejectMissingRequiredPayloads() {
        assertThatNullPointerException().isThrownBy(() -> ScopeTermination.failed(null, "member"));
        assertThatNullPointerException().isThrownBy(() -> ScopeTermination.cancelled(null));
    }

    @Test
    void diagnosticNameUsesTheCancellationReasonKind() {
        ScopeTermination termination = ScopeTermination.cancelled(CancellationReason.deadlineExceeded("batch"));

        assertThat(termination.diagnosticName()).isEqualTo("DEADLINE_EXCEEDED");
    }

    @Test
    void diagnosticNameUsesTheTerminationKindOtherwise() {
        ScopeTermination failed =
                ScopeTermination.failed(FailureCause.userCodeFailure(new IllegalStateException("boom")), "member");

        assertThat(failed.diagnosticName()).isEqualTo("FAILED");
        assertThat(ScopeTermination.succeeded().diagnosticName()).isEqualTo("SUCCESS");
    }

    @Test
    void fromResultsSelectsTheFirstFailureAndPropagatesTheSource() {
        IllegalStateException first = new IllegalStateException("first");
        IllegalStateException second = new IllegalStateException("second");
        List<ImmediateResult<Integer>> results = Arrays.asList(
                ImmediateResult.cancelled(
                        CancellationReason.deadlineExceeded("early"), new CancellationException("early")),
                ImmediateResult.failed(FailureCause.userCodeFailure(first)),
                ImmediateResult.failed(FailureCause.userCodeFailure(second)));

        TaskBatchResult<Integer> batch = fromResults("batch-x", results);
        ScopeTermination termination = batch.termination();

        assertThat(batch.batchName()).isEqualTo("batch-x");
        assertThat(termination.kind()).isEqualTo(ScopeTermination.Kind.FAILED);
        assertThat(termination.failureCause()).isSameAs(results.get(1).failureCause());
        assertThat(termination.failure()).isSameAs(first);
        assertThat(termination.failedTask()).isNull();
        assertThat(termination.cancellationReason()).isNull();
    }

    @Test
    void fromResultsSelectsTheFirstCancellationWhenNoResultFailed() {
        CancellationReason first = CancellationReason.deadlineExceeded("first");
        CancellationReason second = CancellationReason.deadlineExceeded("second");
        List<ImmediateResult<Integer>> results = Arrays.asList(
                ImmediateResult.succeeded(1),
                ImmediateResult.cancelled(first, new CancellationException("first")),
                ImmediateResult.cancelled(second, new CancellationException("second")));

        ScopeTermination termination = fromResults("batch-y", results).termination();

        assertThat(termination.kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
        assertThat(termination.cancellationReason()).isSameAs(first);
        assertThat(termination.failureCause()).isNull();
        assertThat(termination.failedTask()).isNull();
    }

    @Test
    void fromResultsPrefersTheFirstDirectCancellationOverAnEarlierCascade() {
        CancellationException cascade = new CancellationException("cascade");
        CancellationReason direct = CancellationReason.cancelledByCaller("batch");
        TaskBatchResult<Integer> batch = fromResults(
                "batch",
                Arrays.asList(
                        ImmediateResult.cancelled(CancellationReason.abortedByFailFast("batch"), cascade),
                        ImmediateResult.cancelled(direct, new CancellationException("first direct")),
                        ImmediateResult.cancelled(
                                CancellationReason.cancelledByCaller("batch"),
                                new CancellationException("second direct"))));

        assertThat(batch.termination().cancellationReason()).isSameAs(direct);
        assertThatThrownBy(batch::orThrow).isSameAs(cascade);
    }

    @Test
    void fromResultsReturnsSuccessWhenEveryResultSucceeded() {
        ScopeTermination termination = fromResults(
                        "batch-z", Arrays.asList(ImmediateResult.succeeded("a"), ImmediateResult.succeeded(null)))
                .termination();

        assertThat(termination.kind()).isEqualTo(ScopeTermination.Kind.SUCCESS);
        assertThat(termination.successful()).isTrue();
        assertThat(termination.failureCause()).isNull();
        assertThat(termination.cancellationReason()).isNull();
        assertThat(termination.failedTask()).isNull();
    }

    private static <T> TaskBatchResult<T> fromResults(String batchName, List<ImmediateResult<T>> results) {
        return new TaskBatchResult<>(
                batchName, results, Collections.nCopies(results.size(), null), Collections.emptyMap());
    }

    @Test
    void toStringRendersEachBranchWithItsPayload() {
        IllegalStateException boom = new IllegalStateException("boom");

        assertThat(ScopeTermination.succeeded().toString()).isEqualTo("ScopeTermination[kind=SUCCESS]");
        assertThat(ScopeTermination.failed(FailureCause.userCodeFailure(boom), "member")
                        .toString())
                .isEqualTo(
                        "ScopeTermination[kind=FAILED, failedTask=member, failure=FailureCause[kind=USER_CODE_FAILURE,"
                                + " cause=java.lang.IllegalStateException]]");
        assertThat(ScopeTermination.cancelled(CancellationReason.deadlineExceeded("batch"))
                        .toString())
                .isEqualTo("ScopeTermination[kind=CANCELLED,"
                        + " cancellation=CancellationReason[kind=DEADLINE_EXCEEDED, source=batch]]");
    }
}
