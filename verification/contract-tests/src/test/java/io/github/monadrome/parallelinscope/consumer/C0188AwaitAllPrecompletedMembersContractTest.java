package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.common.util.concurrent.Futures;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.GroupStep;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0188")
class C0188AwaitAllPrecompletedMembersContractTest {
    @Test
    void testContractTdd004AwaitAllSkipsCombineAndPreservesFailure() {
        final ParId executorId = ParId.of("candidate-executor");
        final ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            try (ParRuntime runtime = ParRuntime.builder()
                    .register(executorId, executor)
                    .defaultPar(executorId)
                    .build()) {
                final TaskKey<String> successKey = TaskKey.named("success");
                final TaskKey<String> failureKey = TaskKey.named("failure");
                final TaskKey<String> combinedKey = TaskKey.named("combined");
                final AtomicInteger combineCalls = new AtomicInteger();
                final IllegalStateException memberFailure = new IllegalStateException("member failed");

                final GroupStep group = runtime.group("await-all-skip-combine", Duration.ofMinutes(5))
                        .joinPolicy(JoinPolicy.AWAIT_ALL)
                        .adopt(successKey, Futures.<String>immediateFuture("ok"))
                        .adopt(failureKey, Futures.<String>immediateFailedFuture(memberFailure));

                final TaskGroupResult<String> result = group.combine(combinedKey, runtime.defaultPar(), values -> {
                            combineCalls.incrementAndGet();
                            return "combined";
                        })
                        .runAll();

                assertEquals(
                        TaskTermination.Kind.SUCCESS,
                        result.resultOf(successKey).termination().kind());
                assertEquals(
                        TaskTermination.Kind.FAILED,
                        result.resultOf(failureKey).termination().kind());
                assertEquals(ScopeTermination.Kind.FAILED, result.termination().kind());
                assertEquals("failure", result.failedTaskName());
                assertEquals(
                        TaskTermination.Kind.CANCELLED,
                        result.terminalResult().termination().kind());
                assertEquals(
                        CancellationReason.Kind.ABORTED_BY_FAIL_FAST,
                        result.terminalResult().cancellationReason().kind());
                assertEquals(0, combineCalls.get());
            }
        } finally {
            executor.shutdownNow();
        }
    }
}
