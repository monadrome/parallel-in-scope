package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.base.Verify;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Late-failure logging after cancellation: a cancellation acknowledgement is recorded at {@code
 * FINE} by provenance, every other late failure stays a {@code WARNING} (design/synchronous-scope-exit.md
 * section 4; design/interruption-contract.md sections 2.4 and 3.1).
 *
 * <p>Each execution waits for a fact that happens only after its future settled as cancelled: the
 * kernel's cancellation interrupt ({@code interruptTask()} runs after the cancelled state is
 * published), or an explicit {@code cancel(false)} the test performs before releasing the execution.
 * The late-failure branch is therefore reached deterministically.
 */
@Timeout(10)
class LateFailureLoggingTest {
    private static final String LATE = "failed after cancellation";

    private final Logger logger = Logger.getLogger(ExecutionPhaseHintFuture.class.getName());
    private final List<LogRecord> records = Collections.synchronizedList(new ArrayList<>());
    private final CountDownLatch logged = new CountDownLatch(1);
    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord record) {
            if (record.getMessage() != null && record.getMessage().contains(LATE)) {
                records.add(record);
                logged.countDown();
            }
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
    };

    private Level previousLevel;
    private ExecutorService executor;
    private ParRuntime runtime;
    private Par par;

    @BeforeEach
    void setup() {
        previousLevel = logger.getLevel();
        logger.setLevel(Level.ALL);
        logger.addHandler(handler);
        executor = Executors.newFixedThreadPool(2);
        runtime = ParRuntime.builder().register(ParId.of("worker"), executor).build();
        par = runtime.par(ParId.of("worker"));
    }

    @AfterEach
    void teardown() throws Exception {
        try {
            runtime.close();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(previousLevel);
            Thread.interrupted();
        }
    }

    @Test
    void checkpointAcknowledgementAfterCancellationIsNotAWarning() throws Exception {
        TaskBatchResult<Integer> batch = par.map(
                Collections.singletonList(1),
                i -> {
                    // The kernel interrupts only after the future settled as cancelled, and the
                    // token committed TIMEOUT before cascading to the future.
                    while (!Thread.currentThread().isInterrupted()) {
                        Thread.onSpinWait();
                    }
                    Checkpoints.checkpoint();
                    return i;
                },
                BatchOptions.timeout("loop", Duration.ofMillis(100)).closeGrace(Duration.ofSeconds(2)));

        TerminationAssertions.assertCancelled(
                batch.results().get(0).termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
        LogRecord record = singleRecord();
        assertThat(record.getLevel()).isEqualTo(Level.FINE);
        assertThat(record.getThrown()).isInstanceOf(CheckpointCancellation.class);
    }

    @Test
    void blockingAdapterAcknowledgementAfterKernelInterruptIsNotAWarning() throws Exception {
        // A request-source cancellation has no clock, so only an interrupt can wake the adapter;
        // the translated interrupt is the acknowledgement's cause.
        ArrayBlockingQueue<Integer> empty = new ArrayBlockingQueue<>(1);
        SettableFuture<Void> disconnect = SettableFuture.create();
        CountDownLatch waiting = new CountDownLatch(1);
        Thread canceller = new Thread(() -> {
            try {
                waiting.await();
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            disconnect.set(null);
        });
        canceller.start();
        TaskBatchResult<Integer> batch = par.map(
                Collections.singletonList(1),
                i -> {
                    waiting.countDown();
                    return Checkpoints.checkTake(empty);
                },
                BatchOptions.timeout("take", Duration.ofSeconds(5))
                        .cancelOn(disconnect)
                        .closeGrace(Duration.ofSeconds(2)));
        canceller.join();

        TerminationAssertions.assertScopeCancelled(batch.termination(), CancellationReason.Kind.CANCELLED_BY_CALLER);
        LogRecord record = singleRecord();
        assertThat(record.getLevel()).isEqualTo(Level.FINE);
        assertThat(record.getThrown())
                .isInstanceOf(CheckpointCancellation.class)
                .hasCauseInstanceOf(InterruptedException.class);
    }

    @Test
    void aBusinessFailureAfterAnAdapterWithoutAnAbortStaysAWarning() throws Exception {
        IllegalStateException business = new IllegalStateException("business failure");
        TaskBatchResult<Integer> batch = par.map(
                Collections.singletonList(1),
                i -> {
                    // Uses an adapter (creating the execution's hooks) but registers no abort.
                    Checkpoints.checkSleep(Duration.ofMillis(1));
                    while (!Thread.currentThread().isInterrupted()) {
                        Thread.onSpinWait();
                    }
                    throw business;
                },
                BatchOptions.timeout("plain", Duration.ofMillis(100)).closeGrace(Duration.ofSeconds(2)));

        TerminationAssertions.assertCancelled(
                batch.results().get(0).termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
        LogRecord record = singleRecord();
        assertThat(record.getLevel()).isEqualTo(Level.WARNING);
        assertThat(record.getThrown()).isSameAs(business);
    }

    @Test
    void blockingAdapterReachingTheDeadlineItselfIsNotAWarning() throws Exception {
        ArrayBlockingQueue<Integer> empty = new ArrayBlockingQueue<>(1);
        TaskBatchResult<Integer> batch = par.map(
                Collections.singletonList(1),
                i -> Checkpoints.checkTake(empty),
                BatchOptions.timeout("take", Duration.ofMillis(100)).closeGrace(Duration.ofSeconds(2)));

        TerminationAssertions.assertCancelled(
                batch.results().get(0).termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
        LogRecord record = singleRecord();
        assertThat(record.getLevel()).isEqualTo(Level.FINE);
        assertThat(record.getThrown()).isInstanceOf(CheckpointCancellation.class);
    }

    @Test
    void acknowledgementCarryingACloseFailureStaysAWarning() throws Exception {
        Exception closeFailure = new Exception("late close failure");
        TaskGroupResult<Void> result = runtime.group("ack-close", Duration.ofMillis(100))
                .closeGrace(Duration.ofSeconds(2))
                .par(TaskKey.<Integer>named("resource"), par, () -> {
                    try (AutoCloseable resource = () -> {
                        throw closeFailure;
                    }) {
                        while (!Thread.currentThread().isInterrupted()) {
                            Thread.onSpinWait();
                        }
                        Checkpoints.checkpoint();
                        return 1;
                    }
                })
                .runAll();

        TerminationAssertions.assertCancelled(
                result.resultAt(0).termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
        LogRecord record = singleRecord();
        assertThat(record.getLevel()).isEqualTo(Level.WARNING);
        assertThat(record.getThrown()).isInstanceOf(CheckpointCancellation.class);
        assertThat(Verify.verifyNotNull(record.getThrown()).getSuppressed()).containsExactly(closeFailure);
    }

    @Test
    void rawBlockingCallInterruptedByKernelCancellationIsNotAWarning() throws Exception {
        TaskGroupResult<Void> result = runtime.group("raw-group", Duration.ofMillis(100))
                .closeGrace(Duration.ofSeconds(2))
                .par(TaskKey.<Integer>named("sleeper"), par, () -> {
                    Thread.sleep(TimeUnit.SECONDS.toMillis(30));
                    return 1;
                })
                .runAll();

        TerminationAssertions.assertCancelled(
                result.resultAt(0).termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
        LogRecord record = singleRecord();
        assertThat(record.getLevel()).isEqualTo(Level.FINE);
        assertThat(record.getThrown()).isInstanceOf(InterruptedException.class);
    }

    @Test
    void blockingAdapterInterruptedUnderAnUncommittedTokenIsAUserFailure() throws Exception {
        ArrayBlockingQueue<Integer> empty = new ArrayBlockingQueue<>(1);
        AtomicReference<Boolean> flagRestored = new AtomicReference<>();
        TaskBatchResult<Integer> batch = par.map(
                Collections.singletonList(1),
                i -> {
                    Thread.currentThread().interrupt();
                    try {
                        return Checkpoints.checkTake(empty);
                    } finally {
                        flagRestored.set(Thread.currentThread().isInterrupted());
                    }
                },
                BatchOptions.timeout("foreign-interrupt", Duration.ofSeconds(5)));

        ImmediateResult<Integer> element = batch.results().get(0);
        TerminationAssertions.assertUserFailure(element.termination());
        Throwable failure = Verify.verifyNotNull(element.failure());
        assertThat(failure.getClass()).isEqualTo(LeanCancellationException.class);
        assertThat(failure).hasCauseInstanceOf(InterruptedException.class);
        assertThat(flagRestored.get()).isTrue();
        assertThat(records).isEmpty();
    }

    /** Late failures thrown by an execution released only after an explicit {@code cancel(false)}. */
    enum LateFailure {
        ACKNOWLEDGEMENT(false, () -> CheckpointCancellation.acknowledge("cancel during running", null)),
        ACKNOWLEDGEMENT_WITH_SUPPRESSED(true, () -> {
            CheckpointCancellation acknowledgement = CheckpointCancellation.acknowledge("cancel during running", null);
            acknowledgement.addSuppressed(new IllegalStateException("close"));
            return acknowledgement;
        }),
        USER_LEAN_CANCELLATION(true, () -> new LeanCancellationException("user")),
        USER_CANCELLATION(true, () -> new java.util.concurrent.CancellationException("user")),
        WRAPPED_ACKNOWLEDGEMENT(
                true,
                () -> new IllegalStateException(
                        "wrapped", CheckpointCancellation.acknowledge("cancel during running", null))),
        INTERRUPTED_WITHOUT_DELIVERY(true, () -> new InterruptedException("independent"));

        final boolean warns;
        final java.util.function.Supplier<Exception> failure;

        LateFailure(boolean warns, java.util.function.Supplier<Exception> failure) {
            this.warns = warns;
            this.failure = failure;
        }
    }

    @ParameterizedTest
    @EnumSource(LateFailure.class)
    void lateFailureLevelFollowsProvenanceNotType(LateFailure shape) throws Exception {
        Exception thrown = shape.failure.get();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutionPhaseHintFuture<Void> future = ExecutionPhaseHintFuture.create(() -> {
            entered.countDown();
            Uninterruptibles.awaitUninterruptibly(release);
            throw thrown;
        });
        Thread worker = new Thread(future);
        worker.start();
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(future.cancel(false)).isTrue();
        release.countDown();
        worker.join(TimeUnit.SECONDS.toMillis(5));

        LogRecord record = singleRecord();
        assertThat(record.getLevel()).isEqualTo(shape.warns ? Level.WARNING : Level.FINE);
        assertThat(record.getThrown()).isSameAs(thrown);
    }

    @Test
    void interruptedExceptionAfterTheExecutionRestoredTheKernelInterruptStaysAWarning() throws Exception {
        InterruptedException independent = new InterruptedException("close did not finish");
        Throwable logged = runDeliveredThenThrow(() -> {
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException kernel) {
                Thread.currentThread().interrupt();
            }
            throw independent;
        });
        assertThat(logged).isSameAs(independent);
        assertThat(singleRecord().getLevel()).isEqualTo(Level.WARNING);
    }

    @Test
    void kernelDeliveryDoesNotLeakToTheNextFutureOnTheSameThread() throws Exception {
        ExecutorService single = Executors.newSingleThreadExecutor();
        try {
            CountDownLatch firstEntered = new CountDownLatch(1);
            ExecutionPhaseHintFuture<Void> first = ExecutionPhaseHintFuture.create(() -> {
                firstEntered.countDown();
                new CountDownLatch(1).await();
                return null;
            });
            single.execute(first);
            assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(first.cancel(true)).isTrue();
            assertThat(logged.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(singleRecord().getLevel()).isEqualTo(Level.FINE);
            records.clear();

            CountDownLatch secondLogged = new CountDownLatch(1);
            Handler secondHandler = latchOn(secondLogged);
            logger.addHandler(secondHandler);
            try {
                AtomicReference<Thread> firstThread = new AtomicReference<>();
                AtomicReference<Thread> secondThread = new AtomicReference<>();
                single.submit(() -> firstThread.set(Thread.currentThread())).get(5, TimeUnit.SECONDS);
                CountDownLatch secondEntered = new CountDownLatch(1);
                CountDownLatch secondRelease = new CountDownLatch(1);
                InterruptedException independent = new InterruptedException("no delivery on this run");
                ExecutionPhaseHintFuture<Void> second = ExecutionPhaseHintFuture.create(() -> {
                    secondThread.set(Thread.currentThread());
                    secondEntered.countDown();
                    Uninterruptibles.awaitUninterruptibly(secondRelease);
                    throw independent;
                });
                single.execute(second);
                assertThat(secondEntered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(second.cancel(false)).isTrue();
                secondRelease.countDown();
                assertThat(secondLogged.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(secondThread.get()).isSameAs(firstThread.get());
                LogRecord record = singleRecord();
                assertThat(record.getThrown()).isSameAs(independent);
                assertThat(record.getLevel()).isEqualTo(Level.WARNING);
            } finally {
                logger.removeHandler(secondHandler);
            }
        } finally {
            single.shutdownNow();
            assertThat(single.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    /**
     * A cancellation interrupt that the runner's {@code Thread.interrupt()} refuses was never
     * delivered, so a later {@code InterruptedException} the execution throws on its own, with the
     * flag clear, is an ordinary late failure and stays a {@code WARNING}.
     */
    @Test
    void anIndependentInterruptAfterARefusedDeliveryStaysAWarning() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        InterruptedException independent = new InterruptedException("not caused by the delivery");
        ExecutionPhaseHintFuture<Void> future = ExecutionPhaseHintFuture.create(() -> {
            entered.countDown();
            Uninterruptibles.awaitUninterruptibly(release);
            throw independent;
        });
        Thread worker = new Thread(future) {
            @Override
            public void interrupt() {
                throw new SecurityException("interrupt denied");
            }
        };
        worker.setDaemon(true);
        try {
            worker.start();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> future.cancel(true)).isInstanceOf(SecurityException.class);
            assertThat(future.isCancelled()).isTrue();
            release.countDown();
            LogRecord record = singleRecord();
            assertThat(record.getThrown()).isSameAs(independent);
            assertThat(record.getLevel()).isEqualTo(Level.WARNING);
        } finally {
            release.countDown();
            worker.join(5000);
        }
        assertThat(worker.isAlive()).isFalse();
    }

    /**
     * The runner classifies a late {@code InterruptedException} only after the cancelling thread's
     * {@code Thread.interrupt()} has returned, and only after its own cleanup. The worker's {@code
     * interrupt()} wakes the execution and then holds the delivery open until the worker is seen
     * parked in the exit wait for that delivery (its stack shows {@code awaitInterruptDelivery}) or
     * a record has appeared. The callable must already be released and no record may exist at that
     * point; after release the record is the {@code FINE} acknowledgement. A runner that classified
     * before the wait would publish its record before it could ever be seen parked.
     */
    @Test
    void theRunnerClassifiesTheInterruptOnlyAfterDeliveryReturns() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch delivering = new CountDownLatch(1);
        CountDownLatch releaseDelivery = new CountDownLatch(1);
        ExecutionPhaseHintFuture<Void> future = ExecutionPhaseHintFuture.create(() -> {
            entered.countDown();
            new CountDownLatch(1).await();
            return null;
        });
        Thread worker = new Thread(future) {
            @Override
            public void interrupt() {
                super.interrupt();
                delivering.countDown();
                Uninterruptibles.awaitUninterruptibly(releaseDelivery);
            }
        };
        Thread canceller = new Thread(() -> future.cancel(true));
        worker.setDaemon(true);
        canceller.setDaemon(true);
        try {
            worker.start();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            canceller.start();
            assertThat(delivering.await(5, TimeUnit.SECONDS)).isTrue();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (records.isEmpty() && !parkedInDeliveryWait(worker) && System.nanoTime() < deadline) {
                Thread.sleep(1L);
            }
            assertThat(records)
                    .as("no late-failure record while the delivery is in progress")
                    .isEmpty();
            assertThat(parkedInDeliveryWait(worker)).isTrue();
            assertThat(future.callableReleased())
                    .as("cleanup ran before the wait")
                    .isTrue();
            releaseDelivery.countDown();
            LogRecord record = singleRecord();
            assertThat(record.getThrown()).isInstanceOf(InterruptedException.class);
            assertThat(record.getLevel()).isEqualTo(Level.FINE);
        } finally {
            releaseDelivery.countDown();
            canceller.join(5000);
            worker.join(5000);
        }
        assertThat(worker.isAlive()).isFalse();
    }

    private static boolean parkedInDeliveryWait(Thread thread) {
        for (StackTraceElement frame : thread.getStackTrace()) {
            if (frame.getMethodName().equals("awaitInterruptDelivery")) {
                return true;
            }
        }
        return false;
    }

    /** Runs {@code taskCode} on a worker, cancels it with interrupt once entered, returns the logged failure. */
    private Throwable runDeliveredThenThrow(java.util.concurrent.Callable<Void> taskCode) throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        ExecutionPhaseHintFuture<Void> future = ExecutionPhaseHintFuture.create(() -> {
            entered.countDown();
            return taskCode.call();
        });
        Thread worker = new Thread(future);
        worker.start();
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(future.cancel(true)).isTrue();
        worker.join(TimeUnit.SECONDS.toMillis(5));
        return Verify.verifyNotNull(singleRecord().getThrown());
    }

    private LogRecord singleRecord() throws InterruptedException {
        assertThat(logged.await(5, TimeUnit.SECONDS)).isTrue();
        synchronized (records) {
            assertThat(records).hasSize(1);
            return records.get(0);
        }
    }

    private static Handler latchOn(CountDownLatch latch) {
        return new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getMessage() != null && record.getMessage().contains(LATE)) {
                    latch.countDown();
                }
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
    }
}
