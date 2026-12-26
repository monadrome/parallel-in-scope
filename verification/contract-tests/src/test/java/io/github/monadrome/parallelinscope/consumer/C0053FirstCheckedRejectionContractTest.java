package io.github.monadrome.parallelinscope.consumer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskExitObservation;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** A checked failure that cannot be rendered still rejects every position before mapper entry. */
@Tag("C-0053")
class C0053FirstCheckedRejectionContractTest extends StoppedBatchFixture {

    @Test
    void firstHandoffRejectsEntireWindow() throws Exception {
        executor.reject(0, unprintable());
        exercise(2, par -> {
            TaskBatchResult<Integer> batch = finish(map(par, options(2), false));
            rejected(batch, 0);
            confirmed(batch, List.of());
            effects(1, List.of());
        });
    }
}

/** Drives accepted commands explicitly and records context copies before the first handoff. */
abstract class StoppedBatchFixture {
    static final List<Integer> INPUT = List.of(0, 1, 2, 3, 4);
    private static final String NAME = "bounded";
    static final int LIMIT = 10;
    private static final int SEED = 41;

    final ExecutorService drivers = Executors.newCachedThreadPool(new ThreadFactoryBuilder()
            .setDaemon(true)
            .setNameFormat("batch-driver-%d")
            .build());
    final Handoffs executor = new Handoffs();
    final SettableFuture<Void> stop = SettableFuture.create();
    final CountDownLatch mapperHeld = new CountDownLatch(1);
    final CountDownLatch releaseMapper = new CountDownLatch(1);
    final AtomicBoolean holdExpired = new AtomicBoolean();
    private final AtomicInteger original = new AtomicInteger(SEED);
    private final List<AtomicInteger> copies = new CopyOnWriteArrayList<>();
    private final List<AtomicInteger> replays = new CopyOnWriteArrayList<>();
    private final List<AtomicInteger> bindings = new CopyOnWriteArrayList<>();
    final List<Integer> entered = new CopyOnWriteArrayList<>();
    private final List<Integer> values = new CopyOnWriteArrayList<>();

    private final TransmittableThreadLocal<AtomicInteger> context = new TransmittableThreadLocal<AtomicInteger>() {
        @Override
        public AtomicInteger childValue(AtomicInteger parent) {
            return null;
        }

        @Override
        public AtomicInteger copy(AtomicInteger parent) {
            AtomicInteger copy = new AtomicInteger(parent.get());
            copies.add(copy);
            return copy;
        }

        @Override
        protected void beforeExecute() {
            replays.add(get());
        }
    };

    BatchOptions options(int window) {
        return BatchOptions.timeout(NAME, Duration.ofMinutes(2))
                .parallelism(window)
                .closeGrace(Duration.ofSeconds(LIMIT))
                .cancelOn(stop);
    }

    @FunctionalInterface
    interface Scenario {
        void run(Par par) throws Exception;
    }

    void exercise(int window, Scenario scenario) throws Exception {
        executor.slots.set(window);
        ParId id = ParId.of("stopped");
        try (AutoCloseable cleanup = this::cleanUp;
                ParRuntime runtime = ParRuntime.builder().register(id, executor).build()) {
            scenario.run(runtime.par(id));
            runtime.close();
            assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(LIMIT)));
            assertFalse(executor.isShutdown());
        }
    }

    private void cleanUp() throws Exception {
        releaseMapper.countDown();
        try {
            finish(drivers.submit(() -> stop.set(null)));
        } finally {
            executor.shutdownNow();
            drivers.shutdownNow();
            assertTrue(drivers.awaitTermination(LIMIT, SECONDS));
        }
    }

    <T> Future<T> submit(Callable<T> batch) {
        return drivers.submit(() -> {
            context.set(original);
            try {
                T result = batch.call();
                assertSame(original, context.get(), "caller binding");
                return result;
            } finally {
                context.remove();
            }
        });
    }

    Future<TaskBatchResult<Integer>> map(Par par, BatchOptions options, boolean hold) {
        return submit(
                () -> par.batch(options).map(INPUT, i -> mapValue(i, hold)).runAll());
    }

    int mapValue(int index, boolean hold) {
        entered.add(index);
        AtomicInteger binding = context.get();
        bindings.add(binding);
        values.add(binding.getAndIncrement());
        if (hold) {
            mapperHeld.countDown();
            if (!Uninterruptibles.awaitUninterruptibly(releaseMapper, 4L * LIMIT, SECONDS)) {
                holdExpired.set(true);
            }
        }
        executor.slots.incrementAndGet();
        return 100 + index;
    }

    Future<?> dispatch(Runnable command) {
        return drivers.submit(() -> {
            AtomicInteger previous = new AtomicInteger(-7);
            context.set(previous);
            try {
                command.run();
                assertSame(previous, context.get(), "worker binding");
                assertEquals(-7, previous.get());
            } finally {
                context.remove();
            }
        });
    }

    static <T> T finish(Future<T> future) throws Exception {
        return future.get(2L * LIMIT, SECONDS);
    }

    static IOException unprintable() {
        return new IOException() {
            @Override
            public String toString() {
                throw new IllegalStateException("executor failure cannot be rendered");
            }
        };
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void throwChecked(Throwable failure) throws E {
        throw (E) failure;
    }

    // Workers are driven explicitly. Removing a command from the queue frees no slot.
    final class Handoffs extends ThreadPoolExecutor {
        final AtomicInteger slots = new AtomicInteger();
        final AtomicInteger attempts = new AtomicInteger();
        final AtomicBoolean overWindow = new AtomicBoolean();
        final CountDownLatch rejecting = new CountDownLatch(1);
        volatile List<AtomicInteger> prepared = List.of();
        boolean inline;
        int rejectAt = -1;
        IOException failure;

        Handoffs() {
            super(INPUT.size(), INPUT.size(), 0, SECONDS, new LinkedBlockingQueue<>());
        }

        void reject(int position, IOException reason) {
            rejectAt = position;
            failure = reason;
        }

        @Override
        public void execute(Runnable command) {
            int position = attempts.getAndIncrement();
            if (slots.getAndDecrement() <= 0) {
                overWindow.set(true);
            }
            if (position == 0) {
                prepared = new ArrayList<>(copies);
                original.set(-1);
            }
            if (position == rejectAt) {
                rejecting.countDown();
                StoppedBatchFixture.<RuntimeException>throwChecked(failure);
            } else if (inline) {
                AtomicInteger previous = context.get();
                command.run();
                assertSame(previous, context.get(), "inline binding");
            } else {
                getQueue().add(command);
            }
        }

        Runnable takeAccepted() throws InterruptedException {
            Runnable command = getQueue().poll(LIMIT, SECONDS);
            assertNotNull(command, "next accepted handoff");
            return command;
        }

        // The executor has reached the refusal. The caller may still be processing it.
        void awaitRejection() throws InterruptedException {
            assertTrue(rejecting.await(LIMIT, SECONDS), "rejection boundary");
        }
    }

    void effects(int handoffs, List<Integer> expected) {
        assertEquals(handoffs, executor.attempts.get());
        assertFalse(executor.overWindow.get(), "handoff while the window was full");
        List<Integer> actual = new ArrayList<>(entered);
        Collections.sort(actual);
        assertEquals(expected, actual);
        for (AtomicInteger copy : executor.prepared) {
            assertEquals(bindings.contains(copy), replays.contains(copy), "prepared context replay");
        }
        assertEquals(Collections.nCopies(expected.size(), SEED), values);
        assertTrue(
                new HashSet<>(executor.prepared).size() >= INPUT.size(), "independent captures before first handoff");
        assertTrue(executor.prepared.containsAll(bindings));
        assertEquals(expected.size(), new HashSet<>(bindings).size());
    }

    void awaitAllRejection(TaskBatchResult<Integer> batch) throws Exception {
        succeeded(batch.results().get(0), 0);
        succeeded(batch.results().get(1), 1);
        rejected(batch, 2);
        confirmed(batch, List.of(0, 1));
        effects(3, List.of(0, 1));
    }

    void rejected(TaskBatchResult<Integer> batch, int position) {
        for (int i = position; i < INPUT.size(); i++) {
            ImmediateResult<Integer> result = batch.results().get(i);
            assertEquals(TaskTermination.Kind.FAILED, result.termination().kind());
            assertEquals(
                    FailureCause.Kind.SUBMISSION_REJECTED, result.failureCause().kind());
            Throwable stored = result.throwable();
            assertSame(stored, result.failureCause().cause());
            assertEquals(
                    "io.github.monadrome.parallelinscope.SubmissionException",
                    stored.getClass().getName());
            assertSame(executor.failure, stored.getCause());
        }
        ImmediateResult<Integer> first = batch.results().get(position);
        Throwable stored = first.throwable();
        assertSame(first, batch.failedTaskResult().orElseThrow());
        assertEquals(ScopeTermination.Kind.FAILED, batch.termination().kind());
        assertEquals(
                FailureCause.Kind.SUBMISSION_REJECTED,
                batch.termination().failureCause().kind());
        assertSame(stored, batch.termination().failure());
        assertSame(stored, batch.termination().failureCause().cause());
        Throwable thrown = assertThrows(Throwable.class, batch::orThrow);
        if (stored instanceof RuntimeException || stored instanceof Error) {
            assertSame(stored, thrown);
        } else {
            assertTrue(thrown instanceof CompletionException);
            assertSame(stored, thrown.getCause());
        }
    }

    static void callerStopped(TaskBatchResult<Integer> batch, int runningIndex) {
        assertEquals(ScopeTermination.Kind.CANCELLED, batch.termination().kind());
        assertEquals(
                CancellationReason.Kind.CANCELLED_BY_CALLER,
                batch.termination().cancellationReason().kind());
        assertTrue(batch.failedTaskResult().isEmpty());
        assertEquals(INPUT.size(), batch.results().size());
        for (ImmediateResult<Integer> result : batch.results()) {
            cancelled(result, CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        }
        assertFalse(batch.executionExitConfirmed());
        assertTrue(batch.unexitedExecutions().getOrDefault(NAME, 0) >= 1);
        assertEquals(INPUT.size(), batch.completions().size());
        assertNull(batch.completions().get(runningIndex));
    }

    static void succeeded(ImmediateResult<Integer> result, int index) throws Exception {
        assertEquals(TaskTermination.Kind.SUCCESS, result.termination().kind());
        assertEquals(Integer.valueOf(100 + index), result.valueOrThrow());
    }

    static void cancelled(ImmediateResult<Integer> result, CancellationReason.Kind kind) {
        assertEquals(TaskTermination.Kind.CANCELLED, result.termination().kind());
        assertEquals(kind, result.cancellationReason().kind());
    }

    static void confirmed(TaskBatchResult<Integer> batch, List<Integer> ran) {
        assertTrue(batch.executionExitConfirmed());
        assertTrue(batch.unexitedExecutions().isEmpty());
        observations(batch.results(), batch.completions(), ran);
    }

    static void observations(
            List<ImmediateResult<Integer>> results,
            List<TaskExitObservation<Integer>> observations,
            List<Integer> ran) {
        assertEquals(INPUT.size(), results.size());
        assertEquals(INPUT.size(), observations.size());
        for (int i : INPUT) {
            TaskExitObservation<Integer> observation = observations.get(i);
            assertNotNull(observation);
            assertEquals(i, observation.taskIndex());
            TaskTermination<Integer> actual = observation.termination();
            ImmediateResult<Integer> result = results.get(i);
            assertEquals(result.termination().kind(), actual.kind());
            if (actual.kind() == TaskTermination.Kind.SUCCESS) {
                assertEquals(Integer.valueOf(100 + i), actual.value());
                assertEquals(actual.value(), observation.result());
            } else if (actual.kind() == TaskTermination.Kind.FAILED) {
                assertEquals(result.failureCause().kind(), actual.failureCause().kind());
                assertSame(result.throwable(), actual.failureCause().cause());
                assertSame(result.throwable(), observation.failure());
            } else {
                assertEquals(
                        result.cancellationReason().kind(),
                        actual.cancellationReason().kind());
            }
            if (!ran.contains(i)) {
                assertEquals(0L, observation.startTimeNanos());
                assertEquals(0L, observation.endTimeNanos());
                assertEquals(Duration.ZERO, observation.waitTime());
                assertEquals(Duration.ZERO, observation.executionTime());
                assertEquals(Duration.ZERO, observation.totalTime());
            }
        }
    }
}
