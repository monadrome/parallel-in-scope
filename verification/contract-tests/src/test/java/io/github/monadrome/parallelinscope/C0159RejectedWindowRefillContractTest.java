package io.github.monadrome.parallelinscope;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0159")
class C0159RejectedWindowRefillContractTest {
    @Test
    void rejectedRefillPreservesSuccessAndRejectsTheRemainingWindow() throws Exception {
        RejectedExecutionException rejection = new RejectedExecutionException("refill") {
            @Override
            public String toString() {
                throw new IllegalStateException("diagnostic rendering failed");
            }
        };
        AtomicInteger attempts = new AtomicInteger();
        AtomicBoolean firstMapperCompleted = new AtomicBoolean();
        AtomicBoolean mapperCompletedAtRejection = new AtomicBoolean();
        ThreadPoolExecutor executor =
                new ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>()) {
                    @Override
                    public void execute(Runnable command) {
                        if (attempts.incrementAndGet() != 1) {
                            mapperCompletedAtRejection.set(firstMapperCompleted.get());
                            throw rejection;
                        }
                        super.execute(command);
                    }
                };
        ConcurrentLinkedQueue<Integer> entered = new ConcurrentLinkedQueue<>();
        ParId id = ParId.of("one-handoff");
        try (ParRuntime runtime = ParRuntime.builder().register(id, executor).build()) {
            try {
                TaskBatchResult<Integer> batch = runtime.par(id)
                        .batch("refill", Duration.ofSeconds(30))
                        .joinPolicy(JoinPolicy.AWAIT_ALL)
                        .closeGrace(Duration.ofSeconds(10))
                        .parallelism(1)
                        .map(List.of(1, 2, 3), input -> {
                            entered.add(input);
                            int value = input * 10;
                            firstMapperCompleted.set(true);
                            return value;
                        })
                        .runAll();

                assertTrue(batch.executionExitConfirmed());
                assertEquals(2, attempts.get());
                assertTrue(mapperCompletedAtRejection.get());
                assertEquals(List.of(1), new ArrayList<>(entered));
                assertEquals(3, batch.results().size());
                assertEquals(Integer.valueOf(10), batch.results().get(0).valueOrThrow());
                assertEquals(ScopeTermination.Kind.FAILED, batch.termination().kind());
                assertEquals(
                        FailureCause.Kind.SUBMISSION_REJECTED,
                        java.util.Objects.requireNonNull(batch.termination().failureCause())
                                .kind());
                assertEquals(3, batch.completions().size());
                TaskExitObservation<Integer> success = batch.completions().get(0);
                assertNotNull(success);
                assertTrue(success.successful());
                assertEquals(Integer.valueOf(10), success.result());
                for (int index = 1; index < 3; index++) {
                    ImmediateResult<Integer> result = batch.results().get(index);
                    assertEquals(
                            TaskTermination.Kind.FAILED, result.termination().kind());
                    assertEquals(
                            FailureCause.Kind.SUBMISSION_REJECTED,
                            java.util.Objects.requireNonNull(result.failureCause())
                                    .kind());
                    assertTrue(hasCause(java.util.Objects.requireNonNull(result.throwable()), rejection));
                    TaskExitObservation<Integer> observation =
                            batch.completions().get(index);
                    assertNotNull(observation);
                    assertEquals(
                            TaskTermination.Kind.FAILED,
                            observation.termination().kind());
                    assertEquals(
                            FailureCause.Kind.SUBMISSION_REJECTED,
                            java.util.Objects.requireNonNull(
                                            observation.termination().failureCause())
                                    .kind());
                    assertTrue(hasCause(
                            java.util.Objects.requireNonNull(
                                            observation.termination().failureCause())
                                    .cause(),
                            rejection));
                }
            } finally {
                runtime.close();
                assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(10)));
            }
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private static boolean hasCause(Throwable current, Throwable expected) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        while (current != null && seen.add(current)) {
            if (current == expected) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
