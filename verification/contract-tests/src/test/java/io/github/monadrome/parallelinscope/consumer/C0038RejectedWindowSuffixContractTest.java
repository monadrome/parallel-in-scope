package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * An unsuccessful handoff fails the unsubmitted suffix and preserves the original cause and earlier success.
 */
@Tag("C-0038")
class C0038RejectedWindowSuffixContractTest extends ExecutionContextFixture {

    @Test
    void rejectionFailsExactUnsubmittedSuffix() {
        for (int accepted : List.of(0, 1)) {
            RejectedExecutionException refusal = new RejectedExecutionException("refusal");
            AtomicInteger attempts = new AtomicInteger();
            List<Integer> entered = new CopyOnWriteArrayList<>();
            ExecutorService limited = intercept(command -> {
                if (attempts.getAndIncrement() == accepted) {
                    throw refusal;
                }
                worker.execute(command);
            });
            try (ParRuntime rt = runtime(limited, direct)) {
                List<Integer> inputs = List.of(0, 1, 2, 3);
                var result = rt.defaultPar()
                        .map(
                                inputs,
                                i -> {
                                    entered.add(i);
                                    return i;
                                },
                                options(1).joinPolicy(JoinPolicy.AWAIT_ALL));
                assertThat(entered).containsExactlyElementsOf(inputs.subList(0, accepted));
                assertThat(attempts.get()).isEqualTo(accepted + 1);
                assertThat(result.executionExitConfirmed()).isTrue();
                if (accepted == 1) {
                    assertThat(result.results().get(0).successful()).isTrue();
                    assertThat(result.results().get(0).termination().value()).isZero();
                }
                for (int i = accepted; i < inputs.size(); i++) {
                    rejected(result.results().get(i), refusal);
                    var exit = result.completions().get(i);
                    assertThat(exit.taskIndex()).isEqualTo(i);
                    assertThat(exit.termination().failureCause().kind())
                            .isEqualTo(FailureCause.Kind.SUBMISSION_REJECTED);
                    neverStarted(exit);
                }
            }
        }
    }
}
