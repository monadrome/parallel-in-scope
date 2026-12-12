package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0028")
class C0028CheckedGroupCombineFailureContractTest {
    @Test
    void terminalReadWrapsTheCheckedCombineFailure() {
        ParId worker = ParId.of("worker");
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        try (ParRuntime runtime =
                ParRuntime.builder().register(worker, executor).build()) {
            Par par = runtime.par(worker);
            Exception failure = new Exception("combine");
            TaskGroupResult<Integer> group = runtime.group("group", Duration.ofSeconds(10))
                    .par(TaskKey.<Integer>named("member"), par, () -> 4)
                    .combine(TaskKey.<Integer>named("terminal"), par, values -> {
                        throw failure;
                    })
                    .runAll();

            assertThatThrownBy(group::terminalValueOrThrow)
                    .isInstanceOf(CompletionException.class)
                    .hasCauseReference(failure);
        } finally {
            executor.shutdownNow();
        }
    }
}
