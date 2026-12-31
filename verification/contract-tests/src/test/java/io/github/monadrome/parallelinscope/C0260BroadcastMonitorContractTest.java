package io.github.monadrome.parallelinscope;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0260")
class C0260BroadcastMonitorContractTest {
    private static final long WAIT_SECONDS = 10;

    @Test
    void requestAttemptsEveryInterruptWhileAllRefusalMonitorsAreHeld() throws Exception {
        List<Error> refusals = List.of(
                new Error("first worker refused"),
                new Error("second worker refused"),
                new Error("third worker refused"));
        List<Throwable> existingEntries = List.of(
                new IllegalStateException("first existing entry"),
                new IllegalStateException("second existing entry"),
                new IllegalStateException("third existing entry"));
        for (int i = 0; i < refusals.size(); i++) {
            refusals.get(i).addSuppressed(existingEntries.get(i));
        }

        CountDownLatch started = new CountDownLatch(refusals.size());
        CountDownLatch attempted = new CountDownLatch(refusals.size());
        CountDownLatch releaseWorkers = new CountDownLatch(1);
        AtomicBoolean refuseInterrupts = new AtomicBoolean();
        AtomicInteger nextWorker = new AtomicInteger();

        ExecutorService workers = Executors.newFixedThreadPool(refusals.size(), work -> {
            int slot = nextWorker.getAndIncrement();
            String name = "broadcast-worker-" + slot;
            if (slot >= refusals.size()) {
                return new Thread(work, name);
            }

            Error refusal = refusals.get(slot);
            AtomicBoolean recordedAttempt = new AtomicBoolean();
            return new Thread(work, name) {
                @Override
                public void interrupt() {
                    if (refuseInterrupts.get() && Thread.currentThread() != this) {
                        if (recordedAttempt.compareAndSet(false, true)) {
                            attempted.countDown();
                        }
                        throw refusal;
                    }
                    super.interrupt();
                }
            };
        });
        ExecutorService callers = Executors.newFixedThreadPool(2);

        SettableFuture<Boolean> request = SettableFuture.create();
        CompletableFuture<Throwable> escaped = new CompletableFuture<>();
        ListenableFuture<Boolean> signal = new SimpleForwardingListenableFuture<Boolean>(request) {
            @Override
            public void addListener(Runnable listener, Executor executor) {
                super.addListener(
                        () -> {
                            try {
                                listener.run();
                            } catch (Throwable failure) {
                                escaped.complete(failure);
                            }
                        },
                        executor);
            }
        };

        ParId id = ParId.of("broadcast-workers");
        TaskKey<Integer> first = TaskKey.named("first");
        TaskKey<Integer> second = TaskKey.named("second");
        TaskKey<Integer> third = TaskKey.named("third");
        Callable<Integer> stayActive = () -> {
            started.countDown();
            if (!Uninterruptibles.awaitUninterruptibly(releaseWorkers, 60, SECONDS)) {
                throw new AssertionError("Worker release gate timed out");
            }
            return 1;
        };

        try (ParRuntime runtime = ParRuntime.builder().register(id, workers).build()) {
            try {
                Par par = runtime.par(id);
                Future<TaskGroupResult<Void>> group =
                        callers.submit(() -> runtime.group("independent-broadcast", Duration.ofMinutes(3))
                                .joinPolicy(JoinPolicy.AWAIT_ALL)
                                .closeGrace(Duration.ZERO)
                                .cancelOn(signal)
                                .par(first, par, stayActive)
                                .par(second, par, stayActive)
                                .par(third, par, stayActive)
                                .runAll());

                assertTrue(started.await(WAIT_SECONDS, SECONDS), "All three workers must start");

                Future<Boolean> delivery;
                synchronized (refusals.get(0)) {
                    synchronized (refusals.get(1)) {
                        synchronized (refusals.get(2)) {
                            refuseInterrupts.set(true);
                            delivery = callers.submit(() -> request.set(Boolean.TRUE));
                            assertTrue(
                                    attempted.await(WAIT_SECONDS, SECONDS),
                                    "All three workers must be reached while the error monitors are held");
                        }
                    }
                }

                assertEquals(Boolean.TRUE, delivery.get(WAIT_SECONDS, SECONDS));
                Throwable primary = escaped.get(WAIT_SECONDS, SECONDS);
                assertTrue(
                        refusals.stream().anyMatch(refusal -> refusal == primary),
                        "The listener must escape with an original refusal");

                Throwable[] report = primary.getSuppressed();
                assertEquals(3, report.length);
                for (int i = 0; i < refusals.size(); i++) {
                    Error refusal = refusals.get(i);
                    if (refusal == primary) {
                        assertSame(existingEntries.get(i), report[0]);
                    } else {
                        assertTrue(
                                report[1] == refusal || report[2] == refusal,
                                "The other refusal must be directly suppressed");
                        Throwable[] retained = refusal.getSuppressed();
                        assertEquals(1, retained.length);
                        assertSame(existingEntries.get(i), retained[0]);
                    }
                }

                TaskGroupResult<Void> result = group.get(WAIT_SECONDS, SECONDS);
                assertEquals(
                        ScopeTermination.Kind.CANCELLED, result.termination().kind());
                for (TaskKey<Integer> key : List.of(first, second, third)) {
                    assertEquals(
                            TaskTermination.Kind.CANCELLED,
                            result.resultOf(key).termination().kind(),
                            key.name());
                }
                assertFalse(result.executionExitConfirmed(), "Worker bodies are still gated");
            } finally {
                refuseInterrupts.set(false);
                releaseWorkers.countDown();
                runtime.close();
                assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(WAIT_SECONDS)), "The closed runtime must drain");
                assertFalse(workers.isShutdown(), "The worker executor is application-owned");
            }
        } finally {
            callers.shutdownNow();
            workers.shutdownNow();
            assertAll(
                    () -> assertTrue(callers.awaitTermination(WAIT_SECONDS, SECONDS), "Caller executor must terminate"),
                    () -> assertTrue(
                            workers.awaitTermination(WAIT_SECONDS, SECONDS), "Worker executor must terminate"));
        }
    }
}
