package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0126")
class C0126FirstFailureMessageContractTest {
    private static final Duration SCOPE_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(12);

    @Test
    void batchReportKeepsFirstFailureMessageOnOneLine() {
        withRuntime(runtime -> {
            RuntimeException first = new RuntimeException("first marker\nsecond marker\r\nthird marker");
            RuntimeException second = new RuntimeException("different failure marker");
            TaskBatchResult<Integer> result = runtime.defaultPar()
                    .map(
                            List.of(1, 2),
                            item -> {
                                throw item == 1 ? first : second;
                            },
                            options("failure-order").joinPolicy(JoinPolicy.AWAIT_ALL));

            assertFailure(result.results().get(0), first);
            assertFailure(result.results().get(1), second);
            String report = result.reportString();
            assertTrue(report.contains("first marker second marker third marker"), report);
            assertFalse(report.contains(first.getMessage()), report);
        });
    }

    private static void assertFailure(ImmediateResult<?> result, Throwable expected) {
        assertEquals("failure", result.fold(value -> "success", failure -> "failure", reason -> "cancelled"));
        assertTrue(result.throwable() == expected, "failed result must preserve throwable identity");
    }

    private static BatchOptions options(String name) {
        return BatchOptions.timeout(name, SCOPE_TIMEOUT);
    }

    private static void withRuntime(Consumer<ParRuntime> run) {
        assertTimeoutPreemptively(TEST_TIMEOUT, () -> {
            ExecutorService executor = Executors.newFixedThreadPool(2, runnable -> {
                Thread thread = new Thread(runnable, "render-candidate-worker");
                thread.setDaemon(true);
                return thread;
            });
            ParId id = ParId.of("render-candidate");
            try (ParRuntime runtime =
                    ParRuntime.builder().register(id, executor).defaultPar(id).build()) {
                run.accept(runtime);
            } finally {
                executor.shutdownNow();
            }
        });
    }
}
