package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.*;

import io.github.monadrome.parallelinscope.*;
import java.time.Duration;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0130")
class C0130MigratedRejectionDiagnosticsContractTest {
    @Test
    public void rejectedNestedMapRetainsFailureAndSelfDependency() throws Exception {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                1,
                1,
                0L,
                TimeUnit.MILLISECONDS,
                new SynchronousQueue<Runnable>(),
                new ThreadPoolExecutor.AbortPolicy());
        ParId id = ParId.of("direct-handoff");
        TaskKey<TaskBatchResult<Integer>> parent = TaskKey.named("parent");
        AtomicInteger childEntries = new AtomicInteger();

        try (ParRuntime runtime = ParRuntime.builder().register(id, pool).build()) {
            Par par = runtime.par(id);
            TaskGroupResult<Void> group = runtime.group("outer", Duration.ofSeconds(30))
                    .closeGrace(Duration.ofSeconds(10))
                    .par(
                            parent,
                            par,
                            TaskOptions.inheritTimeout(),
                            () -> par.batch(BatchOptions.inheritTimeout("nested")
                                            .closeGrace(Duration.ofSeconds(10)))
                                    .map(Collections.singletonList(7), value -> {
                                        childEntries.incrementAndGet();
                                        return value + 1;
                                    })
                                    .runAll())
                    .runAll();

            assertEquals(ScopeTermination.Kind.SUCCESS, group.termination().kind());
            ImmediateResult<TaskBatchResult<Integer>> parentResult = group.resultOf(parent);
            assertEquals(
                    TaskTermination.Kind.SUCCESS, parentResult.termination().kind());
            assertTrue(group.executionExitConfirmed());
            assertTrue(group.unexitedExecutions().isEmpty());

            TaskBatchResult<Integer> child = parentResult.valueOrThrow();
            assertNotNull(child);
            assertEquals(ScopeTermination.Kind.FAILED, child.termination().kind());
            assertEquals(
                    FailureCause.Kind.SUBMISSION_REJECTED,
                    child.termination().failureCause().kind());
            assertNull(child.termination().cancellationReason());
            assertEquals(1, child.results().size());
            assertEquals(0, childEntries.get());

            ImmediateResult<Integer> rejected = child.results().get(0);
            assertEquals(TaskTermination.Kind.FAILED, rejected.termination().kind());
            assertEquals(
                    FailureCause.Kind.SUBMISSION_REJECTED,
                    rejected.failureCause().kind());
            assertNull(rejected.cancellationReason());
            Throwable stored = rejected.throwable();
            assertNotNull(stored);
            assertSame(rejected.failureCause().cause(), stored);
            assertTrue(rootCause(stored) instanceof RejectedExecutionException);
            assertTrue(child.executionExitConfirmed());
            assertTrue(child.unexitedExecutions().isEmpty());

            ExecutorDependencyReport report = runtime.executorDependencyReport();
            assertEquals(1, report.dependencies().size());
            ExecutorDependencyReport.Dependency dependency =
                    report.dependencies().get(0);
            assertEquals(Collections.singleton(id), dependency.from());
            assertEquals(Collections.singleton(id), dependency.to());
            assertEquals(1, report.cyclicComponents().size());
            assertEquals(
                    Collections.singletonList(Collections.singleton(id)),
                    report.cyclicComponents().get(0).members());
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private static Throwable rootCause(Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        Throwable current = failure;
        while (current.getCause() != null) {
            assertTrue(seen.add(current), "Cyclic throwable cause chain");
            current = current.getCause();
        }
        return current;
    }
}
