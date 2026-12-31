// CONTRACT-TDD-010 | C-06 | A child acknowledgement remains a failure in a live parent.
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.LeanCancellationException;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskExitObservation;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0232")
class C0232ForeignAcknowledgementContractTest {
    @Test
    void passingChildCancellationIntoLiveParentPreservesFailureIdentity() {
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        SettableFuture<Void> signal = SettableFuture.create();
        AtomicReference<LeanCancellationException> acknowledgement = new AtomicReference<>();
        AtomicReference<TaskGroupResult<Void>> childResult = new AtomicReference<>();
        ParId id = ParId.of("inline");
        TaskKey<Void> parent = TaskKey.named("parent");
        TaskKey<Void> child = TaskKey.named("child");

        try (ParRuntime runtime = ParRuntime.builder().register(id, executor).build()) {
            TaskGroupResult<Void> result = runtime.group("root", Duration.ofSeconds(15))
                    .par(parent, runtime.par(id), () -> {
                        childResult.set(runtime.groupInheriting("branch")
                                .cancelOn(signal)
                                .par(child, runtime.par(id), () -> {
                                    signal.set(null);
                                    Thread.interrupted();
                                    try {
                                        Checkpoints.checkpoint();
                                    } catch (LeanCancellationException expected) {
                                        acknowledgement.set(expected);
                                        throw expected;
                                    }
                                    return null;
                                })
                                .runAll());
                        Thread.interrupted();
                        Checkpoints.checkpoint();
                        throw acknowledgement.get();
                    })
                    .runAll();

            LeanCancellationException original = acknowledgement.get();
            assertNotNull(original);
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    childResult.get().termination().cancellationReason().kind());
            assertEquals(
                    FailureCause.Kind.USER_CODE_FAILURE,
                    result.resultOf(parent).failureCause().kind());
            assertSame(original, result.resultOf(parent).throwable());
            assertSame(original, result.termination().failure());
            TaskExitObservation<?> observation = result.members().get(parent.name());
            assertNotNull(observation);
            assertSame(original, observation.failure());
            assertSame(original, observation.termination().failureCause().cause());
            assertSame(original, assertThrows(LeanCancellationException.class, result::orThrow));
        } finally {
            Thread.interrupted();
            executor.shutdownNow();
        }
    }
}
