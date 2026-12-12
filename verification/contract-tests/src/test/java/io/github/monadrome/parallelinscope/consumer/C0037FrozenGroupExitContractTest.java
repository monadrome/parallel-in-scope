package io.github.monadrome.parallelinscope.consumer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * A held member or terminal stays absent from the frozen group observations after it exits.
 */
@Tag("C-0037")
class C0037FrozenGroupExitContractTest extends ExecutionContextFixture {

    @Test
    void groupOmitsUnexitedMemberOrTerminalPermanently() throws Exception {
        try (ParRuntime rt = runtime(worker, direct)) {
            for (boolean terminal : List.of(false, true)) {
                HeldExit held = new HeldExit();
                Future<?> cancellation = caller.submit(held::cancel);
                TaskKey<Integer> member = TaskKey.named("member");
                TaskKey<Integer> last = TaskKey.named("terminal");
                TaskGroupResult<Integer> result;
                try {
                    result = rt.group("group", BUDGET)
                            .closeGrace(Duration.ZERO)
                            .cancelOn(held.signal)
                            .par(member, rt.defaultPar(), () -> terminal ? 1 : held.run())
                            .combine(last, rt.defaultPar(), values -> held.run())
                            .runAll();
                    cancellation.get(WAIT, SECONDS);
                    TaskKey<Integer> running = terminal ? last : member;
                    cancelled(result.resultOf(running), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
                    assertThat(result.executionExitConfirmed()).isFalse();
                    assertThat(result.unexitedExecutions()).containsEntry(running.name(), 1);
                    assertMissing(result, terminal);
                } finally {
                    held.release.countDown();
                }
                worker.submit(() -> {}).get(WAIT, SECONDS);
                assertMissing(result, terminal);
                assertThat(result.executionExitConfirmed()).isFalse();
            }
        }
    }

    private static void assertMissing(TaskGroupResult<Integer> result, boolean terminal) {
        if (terminal) {
            assertThat(result.terminal()).isNull();
        } else {
            assertThat(result.members()).doesNotContainKey("member");
        }
    }
}
