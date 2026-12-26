package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.google.common.util.concurrent.ListenableFuture;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The first handoff and its listener throw distinct errors. The frozen batch retains the handoff error at every position and in aggregate reads. */
@Tag("C-0071")
class C0071InitialRejectionListenerContractTest extends BatchRejectionFixture {

    @Test
    void rc01InitialRejectionSurvivesThrowingCompletionListener() {
        assertTimeoutPreemptively(WATCHDOG, () -> {
            AssertionError rejection = new AssertionError("initial handoff");
            RejectingExecutor executor = new RejectingExecutor(0, rejection, true);
            List<Integer> mapped = new CopyOnWriteArrayList<>();

            TaskBatchResult<Integer> batch = map(executor, options(), index -> {
                mapped.add(index);
                return index;
            });

            assertTrue(mapped.isEmpty(), "A rejected or pending mapper ran");
            assertEquals(1, executor.attempts.get());
            assertRejectedSuffix(batch, 0, rejection);
            assertSelectedFailure(batch, batch.results().get(0).throwable());
            executor.verifyListenerRan();
        });
    }
}

/** Distinguishes accepted mapper entries from handoffs and observes the original rejection after shutdown. */
abstract class BatchRejectionFixture {
    static final List<Integer> INPUT = Arrays.asList(0, 1, 2, 3);
    static final Duration WATCHDOG = Duration.ofSeconds(20);

    static BatchOptions options() {
        return BatchOptions.timeout("release-check", Duration.ofMinutes(2)).parallelism(1);
    }

    static TaskBatchResult<Integer> map(
            RejectingExecutor executor, BatchOptions options, Function<Integer, Integer> mapper)
            throws InterruptedException {
        ParId id = ParId.of("release-check");
        try (ParRuntime runtime =
                ParRuntime.builder().register(id, executor).defaultPar(id).build()) {
            return runtime.defaultPar().batch(options).map(INPUT, mapper).runAll();
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "Test executor did not terminate");
        }
    }

    static void assertRejectedSuffix(TaskBatchResult<Integer> batch, int start, Throwable rejection) {
        assertEquals(INPUT.size(), batch.results().size());
        for (int i = start; i < INPUT.size(); i++) {
            ImmediateResult<Integer> item = batch.results().get(i);
            String position = "input position " + i;
            assertEquals(TaskTermination.Kind.FAILED, item.termination().kind(), position);
            assertEquals(
                    FailureCause.Kind.SUBMISSION_REJECTED, item.failureCause().kind(), position);
            Throwable failure = item.throwable();
            assertNotNull(failure, position);
            assertSame(rejection, failure.getCause(), position);
            ExecutionException thrown = assertThrows(ExecutionException.class, item::valueOrThrow, position);
            assertSame(failure, thrown.getCause(), position);
        }
    }

    static void assertSelectedFailure(TaskBatchResult<Integer> batch, Throwable expected) {
        assertTrue(batch.failedTaskResult().isPresent());
        assertSame(expected, batch.failedTaskResult().get().throwable());
        assertContainsCause(expected, assertThrows(Throwable.class, batch::orThrow));
        assertContainsCause(expected, assertThrows(Throwable.class, batch::valuesOrThrow));
    }

    static void assertContainsCause(Throwable expected, Throwable actual) {
        java.util.Set<Throwable> seen =
                java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Throwable, Boolean>());
        for (Throwable cause = actual; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause == expected) {
                return;
            }
        }
        throw new AssertionError("Aggregate read did not expose the selected failure", actual);
    }

    static final class RejectingExecutor extends ThreadPoolExecutor {
        private final int accepted;
        private final Throwable rejection;
        private final boolean attachListener;
        final AtomicInteger attempts = new AtomicInteger();
        private final AtomicBoolean listenerAttached = new AtomicBoolean();
        private final AtomicBoolean listenerRan = new AtomicBoolean();

        RejectingExecutor(int accepted, Throwable rejection, boolean attachListener) {
            super(1, 1, 0L, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>(), task -> {
                Thread worker = new Thread(task, "release-check-worker");
                worker.setDaemon(true);
                return worker;
            });
            this.accepted = accepted;
            this.rejection = rejection;
            this.attachListener = attachListener;
        }

        @Override
        public void execute(Runnable command) {
            if (attempts.getAndIncrement() < accepted) {
                super.execute(command);
                return;
            }
            if (attachListener && command instanceof ListenableFuture<?>) {
                ((ListenableFuture<?>) command)
                        .addListener(
                                () -> {
                                    listenerRan.set(true);
                                    throw new AssertionError("rejection completion listener");
                                },
                                Runnable::run);
                listenerAttached.set(true);
            }
            if (rejection instanceof Error) {
                throw (Error) rejection;
            }
            throw (RuntimeException) rejection;
        }

        void verifyListenerRan() {
            assumeTrue(listenerAttached.get(), "Rejected command did not expose the public ListenableFuture interface");
            assertTrue(listenerRan.get(), "Rejection did not invoke the attached listener");
        }
    }
}
