package io.github.monadrome.parallelinscope;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Tag("C-0011")
class C0011RaceDecisionWakesAdapterContractTest {
    private ExecutorService executor;
    private ParRuntime runtime;
    private Par par;

    @BeforeEach
    void createRuntime() {
        executor = Executors.newFixedThreadPool(6);
        runtime = ParRuntime.builder().register(ParId.of("contract"), executor).build();
        par = runtime.par(ParId.of("contract"));
    }

    @AfterEach
    void closeRuntimeAndExecutor() {
        try {
            if (runtime != null) {
                runtime.close();
            }
        } finally {
            if (executor != null) {
                executor.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(60)
    void raceDecisionWakesAdapter() throws Exception {
        CountDownLatch adapterEntered = new CountDownLatch(1);
        AtomicReference<Thread> adapterThread = new AtomicReference<>();
        SignallingLatch blocker = new SignallingLatch(adapterEntered, adapterThread);
        AtomicLong cancellationTriggeredNanos = new AtomicLong();
        AtomicBoolean cancellationTriggered = new AtomicBoolean();
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        Future<BatchRaceResult<String>> call =
                caller.submit(() -> par.batch(options("race-adapter", Duration.ofSeconds(30)))
                        .map(Arrays.asList(0, 1), index -> {
                            if (index == 0) {
                                try {
                                    Checkpoints.checkAwait(blocker, Duration.ofSeconds(20));
                                    return "loser";
                                } catch (RuntimeException exception) {
                                    thrown.set(exception);
                                    throw exception;
                                }
                            }
                            await(adapterEntered);
                            awaitWaiting(adapterThread);
                            cancellationTriggeredNanos.set(System.nanoTime());
                            cancellationTriggered.set(true);
                            return "winner";
                        })
                        .raceK(1));
        BatchRaceResult<String> result;
        try {
            await(adapterEntered);
            result = call.get(2, SECONDS);
        } finally {
            blocker.countDown();
            caller.shutdownNow();
            assertThat(caller.awaitTermination(10, SECONDS))
                    .as("caller executor termination")
                    .isTrue();
        }
        assertThat(cancellationTriggered.get()).as("race decision trigger").isTrue();
        assertThat(System.nanoTime() - cancellationTriggeredNanos.get())
                .as("completion after race decision")
                .isLessThan(SECONDS.toNanos(2));
        assertThat(thrown.get()).isInstanceOf(LeanCancellationException.class);
        assertCancelled(result.results().get(0), CancellationReason.Kind.QUORUM_REACHED);
        assertThat(result.winnerIndices()).containsExactly(1);
    }

    private static BatchOptions options(String name, Duration timeout) {
        return BatchOptions.timeout(name, timeout).closeGrace(Duration.ofSeconds(5));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, SECONDS)).as("coordination latch").isTrue();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    private static void awaitWaiting(AtomicReference<Thread> threadReference) {
        long limit = System.nanoTime() + SECONDS.toNanos(10);
        Thread thread = threadReference.get();
        while (thread != null && thread.getState() != Thread.State.TIMED_WAITING && System.nanoTime() - limit < 0) {
            Thread.yield();
        }
        assertThat(thread).isNotNull();
        assertThat(thread.getState()).as("adapter thread state").isEqualTo(Thread.State.TIMED_WAITING);
    }

    private static void assertCancelled(ImmediateResult<?> result, CancellationReason.Kind reason) {
        assertThat(result.termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
        assertThat(result.cancellationReason()).isNotNull();
        assertThat(result.cancellationReason().kind()).isEqualTo(reason);
    }

    private static final class SignallingLatch extends CountDownLatch {
        private final CountDownLatch entered;
        private final AtomicReference<Thread> waitingThread;

        private SignallingLatch(CountDownLatch entered, AtomicReference<Thread> waitingThread) {
            super(1);
            this.entered = entered;
            this.waitingThread = waitingThread;
        }

        @Override
        public boolean await(long timeout, TimeUnit unit) throws InterruptedException {
            waitingThread.set(Thread.currentThread());
            entered.countDown();
            return super.await(timeout, unit);
        }
    }
}
