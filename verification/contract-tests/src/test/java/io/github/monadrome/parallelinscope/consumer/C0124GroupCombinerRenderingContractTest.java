package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskExitObservation;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

@Tag("C-0124")
class C0124GroupCombinerRenderingContractTest {
    private static final Duration SCOPE_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(12);
    private static final TaskKey<Integer> MEMBER = TaskKey.named("member");
    private static final TaskKey<Integer> TERMINAL = TaskKey.named("terminal");

    @Test
    void groupCombinerFailureSettles() {
        withRuntime(runtime -> {
            ExplodingRenderingFailure failure = new ExplodingRenderingFailure();
            Par par = runtime.defaultPar();
            TaskGroupResult<Integer> result = runtime.group("group-combine", SCOPE_TIMEOUT)
                    .par(MEMBER, par, () -> 1)
                    .combine(TERMINAL, par, values -> {
                        throw failure;
                    })
                    .runAll();

            assertTrue(result.resultOf(MEMBER).successful());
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
