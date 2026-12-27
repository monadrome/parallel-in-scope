package io.github.monadrome.parallelinscope;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.util.concurrent.MoreExecutors;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0158")
class C0158UserCancellationFailureContractTest {
    @Test
    void distinguishesThrowingFromReturningTheSameCancellationException() throws Exception {
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            AtomicInteger renderings = new AtomicInteger();
            CancellationException original = new CancellationException("business failure") {
                @Override
                public String toString() {
                    renderings.incrementAndGet();
                    return "rendered";
                }
            };
            TaskKey<Throwable> thrown = TaskKey.named("thrown");
            TaskKey<Throwable> returned = TaskKey.named("returned");
            ExecutorService executor = MoreExecutors.newDirectExecutorService();
            ParId id = ParId.of("direct");
            try (ParRuntime runtime =
                    ParRuntime.builder().register(id, executor).build()) {
                try {
                    Par par = runtime.par(id);
                    int beforeSettlement = renderings.get();
                    TaskGroupResult<Void> group = runtime.group("independent", Duration.ofSeconds(30))
                            .joinPolicy(JoinPolicy.AWAIT_ALL)
                            .par(thrown, par, () -> {
                                throw original;
                            })
                            .par(returned, par, () -> original)
                            .runAll();

                    ImmediateResult<Throwable> failed = group.resultOf(thrown);
                    assertEquals(
                            TaskTermination.Kind.FAILED, failed.termination().kind());
                    assertEquals(
                            FailureCause.Kind.USER_CODE_FAILURE,
                            java.util.Objects.requireNonNull(failed.failureCause())
                                    .kind());
                    assertSame(original, failed.throwable());
                    assertTrue(group.resultOf(returned).successful());
                    assertSame(original, group.resultOf(returned).valueOrThrow());
                    assertEquals(
                            ScopeTermination.Kind.FAILED, group.termination().kind());
                    assertSame(original, group.termination().failure());
                    assertSame(original, assertThrows(CancellationException.class, group::orThrow));

                    assertEquals(beforeSettlement, renderings.get());
                    int beforeReads = renderings.get();
                    ExecutionException direct = assertThrows(ExecutionException.class, failed::valueOrThrow);
                    assertSame(original, direct.getCause());
                    ExecutionException adapted = assertThrows(
                            ExecutionException.class, () -> failed.asFuture().get(5, TimeUnit.SECONDS));
                    assertSame(original, adapted.getCause());
                    assertEquals(beforeReads, renderings.get());
                } finally {
                    runtime.close();
                    assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(10)));
                }
            } finally {
                executor.shutdownNow();
                assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
            }
        });
    }
}
