package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.GroupValues;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskExitObservation;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(value = 30, unit = TimeUnit.SECONDS)
@Tag("C-0164")
class C0164FailedCombineFinalObservationsContractTest {
    @Test
    void failedCombineRetainsTypedMembersAndAttributesOriginalFailure() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime runtime = null;
        try {
            ParId workers = ParId.of("workers");
            runtime = ParRuntime.builder().register(workers, executor).build();
            Par par = runtime.par(workers);

            TaskKey<String> text = TaskKey.named("text");
            TaskKey<Integer> optionalNumber = TaskKey.named("optionalNumber");
            TaskKey<String> terminal = TaskKey.named("terminal");
            AtomicReference<GroupValues> combineInput = new AtomicReference<>();
            RuntimeException failure = new RuntimeException("combine failed");

            TaskGroupResult<String> result = runtime.group("typed-group", Duration.ofSeconds(10))
                    .closeGrace(Duration.ofSeconds(5))
                    .par(text, par, () -> "member-value")
                    .par(optionalNumber, par, () -> null)
                    .combine(terminal, par, values -> {
                        combineInput.set(values);
                        throw failure;
                    })
                    .runAll();

            ImmediateResult<String> textResult = result.resultOf(text);
            ImmediateResult<Integer> numberResult = result.resultOf(optionalNumber);
            ImmediateResult<String> terminalResult = result.resultOf(terminal);

            assertTrue(textResult.successful());
            assertEquals("member-value", textResult.valueOrThrow());
            assertTrue(numberResult.successful());
            assertNull(numberResult.valueOrThrow());
            assertFalse(terminalResult.successful());
            assertEquals(
                    FailureCause.Kind.USER_CODE_FAILURE,
                    terminalResult.failureCause().kind());
            assertSame(failure, terminalResult.failureCause().cause());
            assertSame(failure, terminalResult.throwable());

            assertEquals(ScopeTermination.Kind.FAILED, result.termination().kind());
            assertSame(failure, result.termination().failure());
            assertEquals(terminal.name(), result.termination().failedTask());
            assertEquals(terminal.name(), result.failedTaskName());
            assertSame(failure, result.failedTaskResult().get().throwable());
            assertSame(failure, assertThrows(RuntimeException.class, result::orThrow));
            assertSame(failure, assertThrows(RuntimeException.class, result::terminalValueOrThrow));
            assertSame(failure, assertThrows(RuntimeException.class, result::valuesOrThrow));
            ImmediateResult<GroupValues> aggregate = result.valuesResult();
            assertEquals(TaskTermination.Kind.FAILED, aggregate.termination().kind());
            assertEquals(
                    FailureCause.Kind.USER_CODE_FAILURE,
                    aggregate.failureCause().kind());
            assertSame(failure, aggregate.failureCause().cause());
            assertSame(failure, aggregate.throwable());

            assertEquals(2, result.results().size());
            assertFalse(result.results().containsKey(terminal.name()));
            TaskKey<String> sameNamedTerminal = TaskKey.named(terminal.name());
            assertThrows(IllegalArgumentException.class, () -> result.resultOf(sameNamedTerminal));

            GroupValues values = combineInput.get();
            assertNotNull(values);
            assertEquals(2, values.size());
            assertEquals("member-value", values.valueOf(text));
            assertNull(values.valueOf(optionalNumber));
            assertEquals("member-value", values.valueAt(0));
            assertNull(values.valueAt(1));
            assertEquals("member-value", values.valueOf(text.name()));

            assertTrue(result.executionExitConfirmed());
            assertTrue(result.unexitedExecutions().isEmpty());
            assertEquals(2, result.members().size());

            TaskExitObservation<?> textObservation = result.members().get(text.name());
            TaskExitObservation<?> numberObservation = result.members().get(optionalNumber.name());
            TaskExitObservation<?> terminalObservation = result.terminal();
            assertNotNull(textObservation);
            assertNotNull(numberObservation);
            assertNotNull(terminalObservation);

            assertEquals(
                    TaskTermination.Kind.SUCCESS, textObservation.termination().kind());
            assertEquals("member-value", textObservation.termination().value());
            assertEquals(
                    TaskTermination.Kind.SUCCESS,
                    numberObservation.termination().kind());
            assertTrue(numberObservation.successful());
            assertNull(numberObservation.termination().value());
            assertEquals(
                    TaskTermination.Kind.FAILED,
                    terminalObservation.termination().kind());
            assertSame(failure, terminalObservation.failure());
            assertSame(failure, terminalObservation.termination().failureCause().cause());
        } finally {
            try {
                if (runtime != null) {
                    runtime.close();
                }
            } finally {
                executor.shutdownNow();
                try {
                    executor.awaitTermination(10, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}
