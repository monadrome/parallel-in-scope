package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.GroupStep;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.LeanCancellationException;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskExitObservation;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0217")
class C0217LocalFailureClassificationContractTest {
    @Test
    void preservesUncommittedExceptionsAndObservationIdentity() {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ParId id = ParId.of("direct");
        Exception[] failures = {
            new CancellationException("other branch"),
            new InterruptedException("business interruption"),
            new TimeoutException("remote timeout"),
            new LeanCancellationException("user supplied")
        };
        AtomicInteger aborts = new AtomicInteger();
        try (ParRuntime runtime = ParRuntime.builder().register(id, direct).build()) {
            GroupStep group = runtime.group("classification", Duration.ofSeconds(10))
                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                    .par(TaskKey.<Integer>named("nullValue"), runtime.par(id), () -> {
                        Checkpoints.onCancellation(aborts::incrementAndGet).close();
                        return null;
                    });
            for (int i = 0; i < failures.length; i++) {
                final Exception failure = failures[i];
                group = group.par(TaskKey.<Integer>named("failure" + i), runtime.par(id), () -> {
                    try (Checkpoints.Registration hook = Checkpoints.onCancellation(aborts::incrementAndGet)) {
                        throw failure;
                    }
                });
            }
            TaskGroupResult<Void> result = group.runAll();
            assertTrue(result.resultAt(0).successful());
            assertNull(result.resultAt(0).termination().value());
            for (int i = 0; i < failures.length; i++) {
                String name = "failure" + i;
                ImmediateResult<?> task = result.resultOf(name);
                assertEquals(TaskTermination.Kind.FAILED, task.termination().kind());
                assertEquals(
                        FailureCause.Kind.USER_CODE_FAILURE, task.failureCause().kind());
                assertSame(failures[i], task.throwable());
                assertSame(failures[i], task.failureCause().cause());
                TaskExitObservation<?> observation = result.members().get(name);
                if (observation != null) {
                    assertEquals(
                            TaskTermination.Kind.FAILED,
                            observation.termination().kind());
                    assertSame(failures[i], observation.failure());
                    assertSame(
                            failures[i],
                            observation.termination().failureCause().cause());
                }
            }
            assertEquals(0, aborts.get());
            assertSame(failures[0], result.termination().failure());
        } finally {
            direct.shutdownNow();
        }
    }
}
