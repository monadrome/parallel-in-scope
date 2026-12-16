package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.GroupStep;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** A refused handoff under AWAIT_ALL lets its sibling run and keeps its failure after the source later settles. */
@Tag("C-0075")
class C0075RejectedAdoptedHandoffContractTest extends AdoptedSourceFixture {

    @Test
    @DisplayName("CONTRACT-TDD-002 registration failure becomes SUBMISSION_REJECTED member")
    void candidate002_registrationFailureBecomesSubmissionRejectedMember() throws Exception {
        ParRuntime rt = newRuntime();
        Par par = rt.defaultPar();
        TaskKey<String> adoptedKey = TaskKey.named("adopted-registration-fails");
        ManualFuture<String> rejected = new ManualFuture<>();
        IllegalStateException registrationFailure = new IllegalStateException("registration failed");
        rejected.failFirstAddListener(registrationFailure);
        rejected.rejectCancellation(true);

        AtomicBoolean siblingRan = new AtomicBoolean(false);
        TaskKey<String> siblingKey = TaskKey.named("sibling");

        GroupStep step = rt.group("handoff", Duration.ofSeconds(5))
                .joinPolicy(JoinPolicy.AWAIT_ALL)
                .closeGrace(Duration.ZERO)
                .adopt(adoptedKey, rejected)
                .par(siblingKey, par, () -> {
                    siblingRan.set(true);
                    return "sibling";
                });

        TaskGroupResult<Void> result = step.runAll();

        assertThat(siblingRan).isTrue();
        assertThat(result.resultOf(siblingKey).termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);

        ImmediateResult<?> member = result.resultOf(adoptedKey);
        assertThat(member.termination().kind()).isEqualTo(TaskTermination.Kind.FAILED);
        assertThat(member.failureCause().kind()).isEqualTo(FailureCause.Kind.SUBMISSION_REJECTED);
        assertThat(causeChainContains(member.failureCause().cause(), registrationFailure))
                .as("submission failure should retain the registration error in its cause chain")
                .isTrue();
        assertThat(rejected.addListenerAttempts()).isGreaterThanOrEqualTo(2);
        assertThat(rejected.cancelCalls()).isGreaterThan(0);
        assertThat(rejected.lastCancelMayInterruptIfRunning()).isTrue();
        assertThat(result.executionExitConfirmed()).isFalse();
        assertThat(result.unexitedExecutions()).containsKey(adoptedKey.name());

        rejected.complete("late");
        rt.close();
        assertThat(rt.awaitQuiescence(Duration.ofSeconds(5))).isTrue();
        assertThat(result.resultOf(adoptedKey).termination().kind()).isEqualTo(TaskTermination.Kind.FAILED);
        assertThat(result.resultOf(adoptedKey).failureCause().kind()).isEqualTo(FailureCause.Kind.SUBMISSION_REJECTED);
    }

    private static boolean causeChainContains(Throwable root, Throwable expected) {
        Throwable current = root;
        for (int depth = 0; current != null && depth < 64; depth++) {
            if (current == expected) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
