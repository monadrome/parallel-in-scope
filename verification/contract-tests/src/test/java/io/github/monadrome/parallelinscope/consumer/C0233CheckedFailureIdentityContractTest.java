// CONTRACT-TDD-011 | C-06 | A user interruption survives hostile exception rendering.
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskExitObservation;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0233")
class C0233CheckedFailureIdentityContractTest {
    @Test
    void uncommittedInterruptedExceptionIsAUserFailure() {
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        InterruptedException original = new InterruptedException() {
            private static final long serialVersionUID = 1L;

            @Override
            public String getMessage() {
                throw new IllegalStateException("message unavailable");
            }

            @Override
            public String toString() {
                throw new IllegalStateException("rendering unavailable");
            }
        };
        ParId id = ParId.of("direct");
        TaskKey<Integer> member = TaskKey.named("member");

        try (ParRuntime runtime = ParRuntime.builder().register(id, executor).build()) {
            TaskGroupResult<Void> result = runtime.group("failure", Duration.ofSeconds(10))
                    .par(member, runtime.par(id), () -> {
                        throw original;
                    })
                    .runAll();

            ImmediateResult<Integer> task = result.resultOf(member);
            assertEquals(
                    FailureCause.Kind.USER_CODE_FAILURE, task.failureCause().kind());
            assertSame(original, task.failureCause().cause());
            assertSame(original, task.throwable());
            assertSame(original, result.termination().failure());
            TaskExitObservation<?> observation = result.members().get(member.name());
            assertNotNull(observation);
            assertSame(original, observation.failure());
            assertSame(original, observation.termination().failureCause().cause());
            ExecutionException transport = assertThrows(ExecutionException.class, task::valueOrThrow);
            assertSame(original, transport.getCause());
            CompletionException aggregate = assertThrows(CompletionException.class, result::valuesOrThrow);
            assertSame(original, aggregate.getCause());
        } finally {
            executor.shutdownNow();
        }
    }
}
