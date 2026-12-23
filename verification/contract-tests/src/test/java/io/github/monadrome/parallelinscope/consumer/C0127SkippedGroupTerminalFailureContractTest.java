package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0127")
class C0127SkippedGroupTerminalFailureContractTest {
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

    // CONTRACT-TDD-004
    @Test
    void memberFailureSkipsCombineAndRetainsUncheckedFailure() {
        RuntimeException business = new RuntimeException("business");
        AtomicBoolean combineRan = new AtomicBoolean();
        TaskKey<String> member = TaskKey.named("member");
        TaskKey<String> combine = TaskKey.named("combine");

        TaskGroupResult<String> result = runtime.group("memberFailure", Duration.ofSeconds(30))
                .par(member, par, () -> {
                    throw business;
                })
                .combine(combine, par, values -> {
                    combineRan.set(true);
                    return "unreachable";
                })
                .runAll();

        assertFalse(combineRan.get());
        assertEquals("member", result.failedTaskName());
        assertTrue(result.failedTaskResult().isPresent());
        assertSame(business, result.failedTaskResult().get().throwable());

        ImmediateResult<String> failed = result.resultOf(member);
        assertEquals(TaskTermination.Kind.FAILED, failed.termination().kind());
        assertEquals(FailureCause.Kind.USER_CODE_FAILURE, failed.failureCause().kind());
        assertSame(business, failed.throwable());
        assertSame(business, result.valuesResult().throwable());
        assertEquals(
                TaskTermination.Kind.CANCELLED,
                result.resultOf(combine).termination().kind());
        assertEquals(
                TaskTermination.Kind.CANCELLED,
                result.terminalResult().termination().kind());

        assertSame(business, assertThrows(RuntimeException.class, result::orThrow));
        assertSame(business, assertThrows(RuntimeException.class, result::valuesOrThrow));
        assertSame(business, assertThrows(RuntimeException.class, result::terminalValueOrThrow));
        ExecutionException execution = assertThrows(ExecutionException.class, failed::valueOrThrow);
        assertSame(business, execution.getCause());
    }
}
