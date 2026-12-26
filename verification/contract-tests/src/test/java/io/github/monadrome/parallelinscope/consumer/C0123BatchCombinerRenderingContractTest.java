package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskExitObservation;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

@Tag("C-0123")
class C0123BatchCombinerRenderingContractTest {
    private static final Duration SCOPE_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(12);

    @Test
    void batchCombinerFailureSettles() {
        withRuntime(runtime -> {
            ExplodingRenderingFailure failure = new ExplodingRenderingFailure();
            Par par = runtime.defaultPar();
            BatchCombinedResult<Integer, Integer> result = par.batch(options("batch-combine"))
                    .map(List.of(1), item -> item)
                    .<Integer>combine(par, values -> {
                        throw failure;
                    })
                    .runAll();

            assertEquals(List.of(1), result.batchResult().valuesOrThrow());
            assertFailure(result.terminalResult(), failure);
            assertTrue(result.executionExitConfirmed());
            assertObservation(result.terminal(), failure);
            assertRethrows(result::terminalValueOrThrow, failure);
            assertRethrows(result::orThrow, failure);
        });
    }

    private static void assertFailure(ImmediateResult<?> result, Throwable expected) {
        assertEquals("failure", result.fold(value -> "success", failure -> "failure", reason -> "cancelled"));
        assertTrue(result.throwable() == expected, "failed result must preserve throwable identity");
    }

    private static void assertObservation(TaskExitObservation<?> observation, Throwable expected) {
        assertEquals(
                "failure",
                observation.termination().fold(value -> "success", failure -> "failure", reason -> "cancelled"));
        assertTrue(observation.failure() == expected, "exit observation must preserve throwable identity");
    }

    private static void assertRethrows(Executable read, RuntimeException expected) {
        RuntimeException actual = assertThrows(RuntimeException.class, read);
        assertTrue(actual == expected, "aggregate read must rethrow the original exception");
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

    private static final class ExplodingRenderingFailure extends RuntimeException {
        @Override
        public String toString() {
            throw new IllegalStateException("toString must not prevent settlement");
        }
    }
}
