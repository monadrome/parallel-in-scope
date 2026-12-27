package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.GroupValues;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskExitObservation;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Tag("C-0170")
class C0170SuccessfulGroupConvergenceContractTest {
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void successfulGroupsFreezeOrderedValuesIncludingNullAndTheEmptyBoundary() throws Exception {
        ExecutorService workerExecutor = Executors.newFixedThreadPool(3);
        ExecutorService readerExecutor = Executors.newSingleThreadExecutor();
        ParRuntime runtime = null;
        AtomicInteger originalRuns = new AtomicInteger();
        AtomicInteger nullRuns = new AtomicInteger();
        AtomicInteger tailRuns = new AtomicInteger();
        TaskKey<Object> originalKey = TaskKey.named("original");
        TaskKey<Object> nullKey = TaskKey.named("nullable");
        TaskKey<Object> tailKey = TaskKey.named("tail");
        Object originalValue = new Object();
        Object tailValue = new Object();
        try {
            ParId workerId = ParId.of("workers");
            runtime = ParRuntime.builder().register(workerId, workerExecutor).build();
            Par memberPar = runtime.par(workerId);

            TaskGroupResult<Void> result = runtime.group("successful-values", Duration.ofSeconds(30))
                    .par(originalKey, memberPar, () -> {
                        originalRuns.incrementAndGet();
                        return originalValue;
                    })
                    .par(nullKey, memberPar, () -> {
                        nullRuns.incrementAndGet();
                        return null;
                    })
                    .par(tailKey, memberPar, () -> {
                        tailRuns.incrementAndGet();
                        return tailValue;
                    })
                    .runAll();

            assertEquals(ScopeTermination.Kind.SUCCESS, result.termination().kind());
            assertTrue(result.termination().successful());
            assertTrue(result.valuesResult().successful());
            assertNull(result.terminalResult());
            assertEquals(
                    Arrays.asList("original", "nullable", "tail"),
                    new ArrayList<>(result.results().keySet()));

            GroupValues values = result.valuesOrThrow();
            assertEquals(3, values.size());
            assertSame(originalValue, values.valueOf(originalKey));
            assertSame(originalValue, values.valueOf("original"));
            assertSame(originalValue, values.valueAt(0));
            assertNull(values.valueOf(nullKey));
            assertNull(values.valueOf("nullable"));
            assertNull(values.valueAt(1));
            assertSame(tailValue, values.valueOf(tailKey));
            assertSame(tailValue, values.valueOf("tail"));
            assertSame(tailValue, values.valueAt(2));

            assertSame(originalValue, result.resultOf(originalKey).valueOrThrow());
            assertSame(originalValue, result.resultOf("original").valueOrThrow());
            assertSame(originalValue, result.resultAt(0).valueOrThrow());
            assertTrue(result.resultOf(nullKey).successful());
            assertNull(result.resultOf(nullKey).valueOrThrow());
            assertNull(result.resultOf("nullable").valueOrThrow());
            assertNull(result.resultAt(1).valueOrThrow());
            assertSame(tailValue, result.resultOf(tailKey).valueOrThrow());
            assertSame(tailValue, result.resultOf("tail").valueOrThrow());
            assertSame(tailValue, result.resultAt(2).valueOrThrow());

            GroupValues transportedValues = result.valuesResult().valueOrThrow();
            assertEquals(3, transportedValues.size());
            assertSame(originalValue, transportedValues.valueOf(originalKey));
            assertNull(transportedValues.valueOf(nullKey));
            assertSame(tailValue, transportedValues.valueOf(tailKey));

            TaskExitObservation<?> originalObservation = result.members().get("original");
            if (originalObservation != null) {
                assertTrue(originalObservation.successful());
                assertSame(originalValue, originalObservation.result());
            }
            TaskExitObservation<?> nullObservation = result.members().get("nullable");
            if (nullObservation != null) {
                assertTrue(nullObservation.successful());
                assertNull(nullObservation.result());
            }

            TaskGroupResult<Void> empty =
                    runtime.group("empty-success", Duration.ofSeconds(30)).runAll();
            assertEquals(ScopeTermination.Kind.SUCCESS, empty.termination().kind());
            assertTrue(empty.results().isEmpty());
            assertTrue(empty.valuesResult().successful());
            assertEquals(0, empty.valuesOrThrow().size());
            assertEquals(0, empty.valuesResult().valueOrThrow().size());
            assertNull(empty.terminalResult());

            runtime.close();
            assertTrue(runtime.closed());

            GroupValues afterClose = result.valuesOrThrow();
            assertSame(originalValue, afterClose.valueOf(originalKey));
            assertNull(afterClose.valueOf(nullKey));
            assertSame(tailValue, afterClose.valueAt(2));
            assertSame(originalValue, result.resultOf(originalKey).valueOrThrow());
            assertEquals(0, empty.valuesOrThrow().size());

            Future<GroupValues> otherReader = readerExecutor.submit(result::valuesOrThrow);
            GroupValues crossThreadValues = otherReader.get(10, TimeUnit.SECONDS);
            assertEquals(3, crossThreadValues.size());
            assertSame(originalValue, crossThreadValues.valueOf(originalKey));
            assertNull(crossThreadValues.valueOf(nullKey));
            assertSame(tailValue, crossThreadValues.valueOf(tailKey));

            assertSame(originalValue, result.valuesOrThrow().valueAt(0));
            assertNull(result.valuesResult().valueOrThrow().valueAt(1));
            assertSame(tailValue, result.valuesOrThrow().valueAt(2));
            assertEquals(1, originalRuns.get());
            assertEquals(1, nullRuns.get());
            assertEquals(1, tailRuns.get());
        } finally {
            if (runtime != null) {
                runtime.close();
            }
            readerExecutor.shutdownNow();
            workerExecutor.shutdownNow();
        }
    }
}
