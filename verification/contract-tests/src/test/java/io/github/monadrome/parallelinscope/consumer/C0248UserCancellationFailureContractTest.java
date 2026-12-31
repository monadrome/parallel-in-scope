// CONTRACT-TDD-006 | Primary source C-06
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskExitObservation;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0248")
class C0248UserCancellationFailureContractTest {
    @Test
    void uncommittedUserCancellationPreservesFailureIdentityEverywhere() {
        CancellationException original = new CancellationException() {
            @Override
            public String toString() {
                throw new IllegalStateException("cannot render");
            }

            @Override
            public String getMessage() {
                throw new IllegalStateException("cannot read message");
            }
        };
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ParId id = ParId.of("inline");
        TaskKey<String> key = TaskKey.named("business");

        try (ParRuntime runtime = ParRuntime.builder().register(id, direct).build()) {
            TaskGroupResult<Void> group = runtime.group("failure", Duration.ofSeconds(10))
                    .par(key, runtime.par(id), () -> {
                        throw original;
                    })
                    .runAll();

            ImmediateResult<String> result = group.resultOf(key);
            assertEquals(ScopeTermination.Kind.FAILED, group.termination().kind());
            assertSame(original, group.termination().failure());
            assertEquals(TaskTermination.Kind.FAILED, result.termination().kind());
            assertEquals(
                    FailureCause.Kind.USER_CODE_FAILURE, result.failureCause().kind());
            assertSame(original, result.failureCause().cause());
            assertSame(original, result.throwable());
            assertNull(result.cancellationReason());

            assertTrue(group.executionExitConfirmed());
            TaskExitObservation<?> observation = group.members().get(key.name());
            assertNotNull(observation);
            assertEquals(TaskTermination.Kind.FAILED, observation.termination().kind());
            assertSame(original, observation.termination().failureCause().cause());
            assertSame(original, observation.failure());
            assertSame(original, assertThrows(CancellationException.class, group::valuesOrThrow));
        } finally {
            direct.shutdownNow();
        }
    }
}
