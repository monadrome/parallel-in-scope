package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.monadrome.parallelinscope.GroupStep;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.Arrays;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** A throwing cancellation leaves the admission failure intact and the next source receives an interrupting request. */
@Tag("C-0076")
class C0076AdoptedCancellationFailureContractTest extends AdoptedSourceFixture {

    @Test
    @DisplayName("CONTRACT-TDD-008 primary admission failure survives source cancel failure")
    void candidate008_primaryAdmissionFailurePreservedWhenSourceCancelThrows() {
        ParRuntime rt = newRuntime();
        TaskKey<String> firstKey = TaskKey.named("cancel-throws");
        TaskKey<String> secondKey = TaskKey.named("cancel-is-recorded");
        ManualFuture<String> first = new ManualFuture<>();
        CancelExplosion cancelExplosion = new CancelExplosion("cancel exploded");
        first.failCancel(cancelExplosion);
        ManualFuture<String> second = new ManualFuture<>();

        GroupStep step = rt.group("cleanup-containment", Duration.ofSeconds(5))
                .joinPolicy(JoinPolicy.AWAIT_ALL)
                .adopt(firstKey, first)
                .adopt(secondKey, second);
        rt.close();
        Throwable primary = catchThrowable(() -> step.runAll());
        try {
            assertThat(primary).isNotNull();
            assertThat(primary).isNotInstanceOf(CancelExplosion.class);
            assertThat(Arrays.asList(primary.getSuppressed())).doesNotContain(primary);
            assertThat(first.cancelCalls()).isGreaterThan(0);
            assertThat(second.cancelCalls()).isGreaterThan(0);
            assertThat(second.isCancelled()).isTrue();
            assertThat(second.lastCancelMayInterruptIfRunning()).isTrue();
        } finally {
            first.complete("late");
        }
    }

    private static final class CancelExplosion extends RuntimeException {
        private static final long serialVersionUID = 1L;

        CancelExplosion(String message) {
            super(message);
        }
    }
}
