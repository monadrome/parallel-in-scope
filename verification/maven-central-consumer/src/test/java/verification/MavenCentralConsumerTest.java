package verification;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.GroupValues;
import io.github.monadrome.parallelinscope.MappedBatch;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskTermination;
import io.github.monadrome.parallelinscope.ScopeContext;
import io.github.monadrome.parallelinscope.ScopeLocal;
import io.github.monadrome.parallelinscope.ScopeStart;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskOptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(value = 15, unit = TimeUnit.SECONDS)
class MavenCentralConsumerTest {

    private static final ParId CONSUMER = ParId.of("consumer-pool");

    @BeforeAll
    static void verifyBuiltArtifact() throws Exception {
        String expectedJar = System.getProperty("parallel-in-scope.expectedJar");
        if (expectedJar != null) {
            Path loadedJar = Paths.get(Par.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            assertTrue(Arrays.equals(Files.readAllBytes(Paths.get(expectedJar)), Files.readAllBytes(loadedJar)),
                    "Consumer loaded different library bytes from " + loadedJar);
        }
    }

    @Test
    void artifactExposesTypedKeysToAJava8Consumer() throws Exception {
        TaskKey<String> user = TaskKey.named("user");
        TaskKey<List<Integer>> orders = TaskKey.named("orders");
        TaskKey<Integer> total = TaskKey.named("total");
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try (ParRuntime runtime = ParRuntime.builder().register(CONSUMER, executor).build()) {
            Par par = runtime.par(CONSUMER);
            TaskGroupResult<Integer> result = runtime.group("keys", Duration.ofSeconds(5))
                    .par(user, par, () -> "alice")
                    .par(orders, par, () -> Arrays.asList(2, 3))
                    .combineValues(total, par, values -> values.valueOf(orders).stream().mapToInt(Integer::intValue).sum())
                    .runAll();
            String name = result.valuesOrThrow().valueOf(user);
            List<Integer> orderValues = result.resultOf(orders).valueOrThrow();
            assertEquals("alice", name);
            assertEquals(Arrays.asList(2, 3), orderValues);
            assertEquals(Integer.valueOf(5), result.resultOf(total).valueOrThrow());
            assertThrows(IllegalArgumentException.class, () -> result.resultOf(TaskKey.named("user")));
            assertThrows(IllegalArgumentException.class, () -> result.valuesOrThrow().valueOf(total));
        } finally {
            executor.shutdownNow();
        }
    }

    private static <S extends ScopeStart<S>> S forRequest(S start, ScopeContext request) {
        return start.baseContext(request).closeGrace(Duration.ofMillis(50));
    }

    @Test
    void aJava8HelperPreservesBothStartTypesAndTheTimingOfEachInput() {
        ScopeLocal<String> tenant = ScopeLocal.named("tenant");
        ScopeLocal<String> trace = ScopeLocal.named("trace");
        ScopeContext request = ScopeContext.empty().with(tenant, "A").with(trace, "incoming");
        TaskKey<String> live = TaskKey.named("live");
        TaskKey<String> saved = TaskKey.named("saved");
        Duration limit = Duration.ofSeconds(5);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (ParRuntime runtime = ParRuntime.builder().register(CONSUMER, worker).build()) {
            Par par = runtime.par(CONSUMER);
            GroupValues values = forRequest(runtime.group("request", limit), request)
                    .binding(trace, "active")
                    .par(live, par, TaskOptions.inheritTimeout().inheritExcept(tenant),
                            () -> trace.get() + "/" + tenant.find().orElse("-"))
                    .par(saved, par, TaskOptions.inheritTimeout().baseContext(request.without(tenant)),
                            () -> trace.get() + "/" + tenant.find().orElse("-"))
                    .runAll().valuesOrThrow();
            assertEquals("active/-", values.valueOf(live));
            assertEquals("incoming/-", values.valueOf(saved));

            List<String> ids = new ArrayList<>();
            MappedBatch<String> batch = forRequest(par.batch("export", limit), request.without(tenant))
                    .parallelism(1)
                    .map(ids, id -> trace.get() + "/" + tenant.find().orElse("-") + "/" + id);
            ids.add("later");
            assertEquals(Arrays.asList("incoming/-/later"), batch.runAll().valuesOrThrow());
            assertThrows(IllegalStateException.class, batch::runAll);
            assertEquals("A", request.get(tenant));
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void explicitBindingsSurviveReplacingTheInheritedSource() {
        ScopeLocal<String> tenant = ScopeLocal.named("tenant");
        ScopeLocal<String> trace = ScopeLocal.named("trace");
        ScopeContext request = ScopeContext.empty().with(tenant, "A").with(trace, "incoming");
        TaskKey<String> inherited = TaskKey.named("inherited");
        TaskKey<String> isolated = TaskKey.named("isolated");
        Duration limit = Duration.ofSeconds(5);
        TaskOptions isolatedInputs = TaskOptions.inheritTimeout()
                .binding(trace, "task").baseContext(request).inheritNone();
        BatchOptions batchInputs = BatchOptions.timeout("bindings", limit)
                .binding(trace, "batch").baseContext(request).inheritNone();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (ParRuntime runtime = ParRuntime.builder().register(CONSUMER, worker).build()) {
            Par par = runtime.par(CONSUMER);
            GroupValues values = runtime.group("bindings", limit)
                    .binding(trace, "superseded").binding(trace, "group")
                    .baseContext(request).inheritNone()
                    .par(inherited, par, () -> trace.get() + "/" + tenant.find().orElse("-"))
                    .par(isolated, par, isolatedInputs, () -> trace.get() + "/" + tenant.find().orElse("-"))
                    .runAll().valuesOrThrow();
            assertEquals("group/-", values.valueOf(inherited));
            assertEquals("task/-", values.valueOf(isolated));
            assertEquals(Arrays.asList("batch/-"), par.batch(batchInputs)
                    .inheritAll()
                    .map(Arrays.asList(1), ignored -> trace.get() + "/" + tenant.find().orElse("-"))
                    .runAll().valuesOrThrow());
            assertEquals("incoming", request.get(trace));
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void adoptedFuturesJoinTheGroupScopeOnJava8() throws Exception {
        TaskKey<String> ready = TaskKey.named("ready");
        TaskKey<String> pending = TaskKey.named("pending");
        TaskKey<String> failing = TaskKey.named("failing");
        TaskKey<String> joined = TaskKey.named("joined");
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try (ParRuntime runtime = ParRuntime.builder().register(CONSUMER, executor).build()) {
            Par par = runtime.par(CONSUMER);
            TaskGroupResult<String> success = runtime.group("adopted", Duration.ofSeconds(5))
                    .adopt(ready, Futures.immediateFuture("a"))
                    .adopt(pending, par, Futures.immediateFuture("b"))
                    .combineValues(joined, par, values -> values.valueOf(ready) + values.valueOf(pending))
                    .runAll();
            assertEquals("ab", success.terminalValueOrThrow());

            SettableFuture<String> never = SettableFuture.create();
            TaskGroupResult<Void> failed = runtime.group("adopted-failure", Duration.ofSeconds(5))
                    .adopt(ready, Futures.immediateFuture("a"))
                    .adopt(pending, never)
                    .par(failing, par, () -> {
                        throw new IllegalStateException("boom");
                    })
                    .runAll();
            assertEquals(ScopeTermination.Kind.FAILED, failed.termination().kind());
            assertTrue(never.isCancelled());
            assertTrue(failed.executionExitConfirmed());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void publishedArtifactCanBeResolvedAndUsed() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime runtime = ParRuntime.builder().register(CONSUMER, executor).build();
        try {
            BatchOptions options = BatchOptions.timeout("consumer-smoke", Duration.ofSeconds(5))
                    .parallelism(2);

            Par par = runtime.par(CONSUMER);
            TaskBatchResult<Integer> result = par.batch(options)
                    .map(Arrays.asList(1, 2), value -> value * 2)
                    .runAll();

            List<ImmediateResult<Integer>> results = result.results();
            assertEquals(2, results.size());
            assertEquals(2, results.get(0).valueOrThrow());
            assertEquals(4, results.get(1).valueOrThrow());
            assertEquals("consumer-smoke", result.completions().get(0).taskName());
            assertEquals(TaskTermination.Kind.SUCCESS, results.get(0).termination().kind());

            assertEquals("consumer-smoke", options.name());
            assertEquals(2, options.parallelism());
            assertEquals(Optional.of(Duration.ofSeconds(5)), options.timeout());
            assertEquals(CONSUMER, par.id());
            assertEquals(runtime, par.runtime());
        } finally {
            runtime.close();
            executor.shutdownNow();
        }
        // The publication probe needs the test JVM's version, even when Maven uses a different JDK.
        String report = System.getProperty("parallel-in-scope.runtimeReport");
        if (report != null) {
            String version = System.getProperty("java.specification.version");
            Files.write(Paths.get(report), version.getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * Exercises a four-member Java 8 consumer using keyed member reads. The public group type does
     * not grow with member count, and the terminal combine never destructures a nested tuple.
     */
    @Test
    void publishedArtifactExposesTheOneShotGroupChain() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime runtime = ParRuntime.builder().register(CONSUMER, executor).build();
        try {
            Par par = runtime.par(CONSUMER);
            TaskKey<String> user = TaskKey.named("user");
            TaskKey<List<String>> names = TaskKey.named("names");
            TaskKey<Integer> count = TaskKey.named("count");
            TaskKey<Boolean> ready = TaskKey.named("ready");
            TaskKey<String> summary = TaskKey.named("summary");
            TaskGroupResult<String> group = runtime
                    .group("consumer-group", Duration.ofSeconds(5))
                    .par(user, par, () -> "alice")
                    .par(names, par, () -> Arrays.asList("a", "b"))
                    .par(count, par, () -> 2)
                    .par(ready, par, () -> true)
                    .combineValues(summary, par, values -> values.valueOf(user) + ":"
                                    + values.valueOf(names).size() + ":"
                                    + values.valueOf(count) + ":"
                                    + values.valueOf(ready))
                    .runAll();

                GroupValues values =
                        group.valuesOrThrow();

                assertEquals(4, values.size());
                assertEquals("alice", values.valueOf(user));
                assertEquals(Arrays.asList("a", "b"), values.valueAt(1));
                assertEquals("alice", group.resultOf(user).valueOrThrow());
                assertEquals(
                        "alice:2:2:true",
                        group.terminalValueOrThrow());
                assertEquals(ScopeTermination.Kind.SUCCESS, group.termination().kind());
        } finally {
            runtime.close();
            executor.shutdownNow();
        }
    }

    @Test
    void classAndOptionsOverloadsInferTheNestedGroupOnJava8() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime runtime = ParRuntime.builder().register(CONSUMER, executor).build();
        try {
            Par par = runtime.par(CONSUMER);
            TaskKey<String> user = TaskKey.named("user");
            TaskKey<Integer> count = TaskKey.named("count");
            TaskKey<String> summary = TaskKey.named("summary");
            TaskGroupResult<String> result = runtime
                    .group("class-options", Duration.ofSeconds(5))
                    .par(user, par, TaskOptions.timeout(Duration.ofSeconds(2)), () -> "alice")
                    .par(count, par, TaskOptions.inheritTimeout(), () -> 2)
                    .combineValues(summary, par, TaskOptions.inheritTimeout(), values -> values.valueOf(user) + ":" + values.valueOf(count))
                    .runAll();

            assertEquals("alice", result.valuesOrThrow().valueOf(user));
            assertEquals(Integer.valueOf(2), result.valuesOrThrow().valueOf(count));
            assertEquals("alice:2", result.terminalValueOrThrow());
            assertEquals(ScopeTermination.Kind.SUCCESS, result.termination().kind());
        } finally {
            runtime.close();
            executor.shutdownNow();
        }
    }

    @Test
    void remainingBudgetReadsTheCurrentTaskToken() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(1);
        ParRuntime runtime = ParRuntime.builder().register(CONSUMER, executor).build();
        try {
            assertEquals(Optional.empty(), Checkpoints.remaining());
            Par par = runtime.par(CONSUMER);
            TaskBatchResult<Optional<Duration>> result = par.batch("budget", Duration.ofSeconds(30))
                    .map(Arrays.asList(1), value -> Checkpoints.remaining())
                    .runAll();

            Optional<Duration> budget = result.results().get(0).valueOrThrow();
            assertTrue(budget.isPresent(), "a scoped task sees its budget");
            assertTrue(!budget.get().isNegative());
            assertTrue(budget.get().compareTo(Duration.ofSeconds(30)) <= 0);
        } finally {
            runtime.close();
            executor.shutdownNow();
        }
    }

    @Test
    void mapAndCombineRunsTheTerminalUnderTheSharedBudget() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime runtime = ParRuntime.builder().register(CONSUMER, executor).build();
        try {
            Par par = runtime.par(CONSUMER);
            BatchCombinedResult<Integer, Integer> combined = par.batch("combine-smoke", Duration.ofSeconds(5))
                    .map(Arrays.asList(1, 2, 3), value -> value * 2)
                    .combine(par, values -> {
                        int sum = 0;
                        for (Integer value : values) {
                            sum += value;
                        }
                        return sum;
                    })
                    .runAll();

            assertEquals(Integer.valueOf(12), combined.terminalValueOrThrow());
            assertEquals(TaskTermination.Kind.SUCCESS, combined.terminalResult().termination().kind());
            assertEquals(3, combined.batchResult().results().size());
            assertTrue(combined.executionExitConfirmed());

            // A failed element leaves the terminal cancelled without running the combine.
            BatchCombinedResult<Integer, Integer> failed = par.batch("combine-fail-fast", Duration.ofSeconds(5))
                    .map(Arrays.asList(1, 2, 3), value -> {
                        if (value == 2) {
                            throw new IllegalArgumentException("expected");
                        }
                        return value;
                    })
                    .<Integer>combine(par, values -> {
                        throw new AssertionError("the combine must not run after an element failure");
                    })
                    .runAll();
            assertEquals(TaskTermination.Kind.CANCELLED, failed.terminalResult().termination().kind());
            assertEquals(TaskTermination.Kind.FAILED, failed.batchResult().results().get(1).termination().kind());
        } finally {
            runtime.close();
            executor.shutdownNow();
        }
    }

    @Test
    void mapAndCombineDeliversNullElementValuesAsNullableEntries() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime runtime = ParRuntime.builder().register(CONSUMER, executor).build();
        try {
            Par par = runtime.par(CONSUMER);
            // A successful null element value arrives as a null entry: the combine input is
            // Combiner<List<@Nullable E>, C>, so the execution null-checks each entry.
            BatchCombinedResult<String, Integer> combined = par.batch("combine-null-entries", Duration.ofSeconds(5))
                    .map(Arrays.asList("a", "b", "c"), value -> "b".equals(value) ? null : value)
                    .combine(par, values -> {
                        int nonNull = 0;
                        for (String value : values) {
                            if (value != null) {
                                nonNull++;
                            }
                        }
                        return nonNull;
                    })
                    .runAll();

            assertEquals(Integer.valueOf(2), combined.terminalValueOrThrow());
            assertEquals(TaskTermination.Kind.SUCCESS, combined.terminalResult().termination().kind());
            assertEquals(3, combined.batchResult().results().size());
            assertEquals(TaskTermination.Kind.SUCCESS, combined.batchResult().results().get(1).termination().kind());
        } finally {
            runtime.close();
            executor.shutdownNow();
        }
    }

    @Test
    void timeoutCancelsRunningTasks() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch started = new CountDownLatch(2);
        CountDownLatch interrupted = new CountDownLatch(2);
        ParRuntime runtime = ParRuntime.builder().register(CONSUMER, executor).build();
        try {
            Par par = runtime.par(CONSUMER);
            TaskBatchResult<Integer> result = par.batch("timeout-contract", Duration.ofMillis(200))
                    .parallelism(2)
                    .map(Arrays.asList(1, 2), value -> awaitInterruption(started, interrupted, value))
                    .runAll();

            assertTrue(started.await(5, TimeUnit.SECONDS), "tasks did not start");
            assertThrows(
                    ExecutionException.class, () -> result.results().get(0).valueOrThrow());
            assertTrue(interrupted.await(5, TimeUnit.SECONDS), "timeout did not interrupt running tasks");
            assertTrue(result.results().stream().allMatch(element -> element.termination().kind() != TaskTermination.Kind.SUCCESS));
        } finally {
            runtime.close();
            executor.shutdownNow();
        }
    }

    @Test
    void failureCancelsSiblingTasks() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(3);
        CountDownLatch siblingsStarted = new CountDownLatch(2);
        CountDownLatch siblingsInterrupted = new CountDownLatch(2);
        ParRuntime runtime = ParRuntime.builder().register(CONSUMER, executor).build();
        try {
            Par par = runtime.par(CONSUMER);
            TaskBatchResult<Integer> result = par.batch("fail-fast-contract", Duration.ofSeconds(10))
                    .parallelism(3)
                    .map(Arrays.asList(1, 2, 3), value -> {
                        if (value == 1) {
                            if (!await(siblingsStarted, 5, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("siblings did not start");
                            }
                            throw new IllegalArgumentException("expected failure");
                        }
                        return awaitInterruption(siblingsStarted, siblingsInterrupted, value);
                    })
                    .runAll();

            assertThrows(
                    ExecutionException.class, () -> result.results().get(0).valueOrThrow());
            assertTrue(siblingsInterrupted.await(5, TimeUnit.SECONDS), "failure did not interrupt sibling tasks");
            assertTrue(result.results().get(1).termination().kind() == TaskTermination.Kind.CANCELLED);
            assertTrue(result.results().get(2).termination().kind() == TaskTermination.Kind.CANCELLED);
        } finally {
            runtime.close();
            executor.shutdownNow();
        }
    }

    @Test
    void outerTimeoutPropagatesToNestedTasks() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(4);
        CountDownLatch innerStarted = new CountDownLatch(2);
        CountDownLatch innerInterrupted = new CountDownLatch(2);
        CountDownLatch releaseOuter = new CountDownLatch(1);
        CountDownLatch innerReturned = new CountDownLatch(1);
        AtomicReference<TaskBatchResult<Integer>> innerResult = new AtomicReference<>();
        ParRuntime runtime = ParRuntime.builder().register(CONSUMER, executor).build();
        try {
            Par par = runtime.par(CONSUMER);
            TaskBatchResult<Integer> outerResult = par.batch("outer-contract", Duration.ofMillis(300))
                    .parallelism(1)
                    .map(Arrays.asList(1), outerValue -> {
                        TaskBatchResult<Integer> nested = par.batch("inner-contract", Duration.ofSeconds(10))
                                .parallelism(2)
                                .map(Arrays.asList(10, 20),
                                        value -> awaitInterruption(innerStarted, innerInterrupted, value))
                                .runAll();
                        innerResult.set(nested);
                        innerReturned.countDown();
                        // Stay in the execution until the test releases it, swallowing the interrupt the
                        // deadline delivers: the outer element must end cancelled by the deadline,
                        // not by the execution racing it with an exception of its own.
                        awaitUninterruptibly(releaseOuter);
                        return outerValue;
                    })
                    .runAll();

            assertTrue(innerStarted.await(5, TimeUnit.SECONDS), "nested tasks did not start");
            assertThrows(
                    ExecutionException.class, () -> outerResult.results().get(0).valueOrThrow());
            assertTrue(innerInterrupted.await(5, TimeUnit.SECONDS), "outer timeout did not interrupt nested tasks");
            assertTrue(innerReturned.await(5, TimeUnit.SECONDS), "nested call did not return");
            assertTrue(innerResult.get().results().stream().allMatch(result -> result.termination().kind() != TaskTermination.Kind.SUCCESS));
        } finally {
            releaseOuter.countDown();
            runtime.close();
            executor.shutdownNow();
        }
    }

    private static int awaitInterruption(
            CountDownLatch started, CountDownLatch interrupted, int value) {
        started.countDown();
        try {
            new CountDownLatch(1).await(10, TimeUnit.SECONDS);
            return value;
        } catch (InterruptedException e) {
            interrupted.countDown();
            Thread.currentThread().interrupt();
            throw new RuntimeException("task interrupted", e);
        }
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean await(CountDownLatch latch, long timeout, TimeUnit unit) {
        try {
            return latch.await(timeout, unit);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("task interrupted while awaiting peers", e);
        }
    }
}
