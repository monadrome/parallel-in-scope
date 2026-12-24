package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0132")
class C0132CheckedGroupAggregateReadsContractTest {
    private ExecutorService pool;
    private ParRuntime runtime;
    private Par par;

    @BeforeEach
    void setUp() {
        pool = Executors.newFixedThreadPool(4);
        ParId id = ParId.of("contract");
        runtime = ParRuntime.builder().register(id, pool).build();
        par = runtime.par(id);
    }

    @AfterEach
    void tearDown() {
        try {
            runtime.close();
        } finally {
            pool.shutdownNow();
        }
    }

    // CONTRACT-TDD-005
    @Test
    void checkedCombineFailureIsRecordedAndWrapped() throws Exception {
        Exception checked = new Exception("checked");
        TaskKey<String> member = TaskKey.named("member");
        TaskKey<String> combine = TaskKey.named("combine");

        TaskGroupResult<String> result = runtime.group("combineFailure", Duration.ofSeconds(30))
                .par(member, par, () -> "ok")
                .combine(combine, par, values -> {
                    throw checked;
                })
                .runAll();

        assertEquals("combine", result.failedTaskName());
        assertTrue(result.failedTaskResult().isPresent());
        assertSame(checked, result.failedTaskResult().get().throwable());
        assertTrue(result.resultOf(member).successful());
        assertEquals("ok", result.resultOf(member).valueOrThrow());
        assertEquals(
                TaskTermination.Kind.FAILED,
                result.terminalResult().termination().kind());
        assertSame(checked, result.terminalResult().throwable());

        CompletionException fromGroup = assertThrows(CompletionException.class, result::orThrow);
        CompletionException fromValues = assertThrows(CompletionException.class, result::valuesOrThrow);
        CompletionException fromTerminal = assertThrows(CompletionException.class, result::terminalValueOrThrow);
        assertSame(checked, fromGroup.getCause());
        assertSame(checked, fromValues.getCause());
        assertSame(checked, fromTerminal.getCause());

        ExecutionException execution = assertThrows(ExecutionException.class, result.terminalResult()::valueOrThrow);
        assertSame(checked, execution.getCause());
    }
}
