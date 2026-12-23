package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.ImmediateResult;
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

@Tag("C-0125")
class C0125AdoptedFailureRenderingContractTest {
    private static final Duration SCOPE_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(12);
    private static final TaskKey<Integer> MEMBER = TaskKey.named("member");

    @Test
    void adoptedFailureKeepsGuavaCause() {
        assertAdoptedFailure(new ExplodingRenderingFailure());
    }

    private static void assertAdoptedFailure(RuntimeException failure) {
        withRuntime(runtime -> {
            SettableFuture<Integer> source = SettableFuture.create();
            assertTrue(source.setException(failure));
            assertFalse(source.isCancelled());

            TaskGroupResult<Void> result = runtime.group("adopted-failure", SCOPE_TIMEOUT)
                    .adopt(MEMBER, source)
                    .runAll();

            assertFailure(result.resultOf(MEMBER), failure);
            assertFailure(result.failedTaskResult().orElseThrow(), failure);
            assertObservation(result.members().get(MEMBER.name()), failure);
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
