package io.github.monadrome.parallelinscope;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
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
import java.util.ArrayList;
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
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.LogRecord;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0260")
class C0260BroadcastMonitorContractTest {
    private static final long WAIT_SECONDS = 10;

    private static class Refusal extends Error {
        private final AtomicBoolean rendered = new AtomicBoolean();

        Refusal(String message) {
            super(message);
        }

        @Override
        public String getMessage() {
            rendered.set(true);
            return super.getMessage();
        }

        @Override
        public String toString() {
            rendered.set(true);
            return super.toString();
        }

        @Override
        public StackTraceElement[] getStackTrace() {
            rendered.set(true);
            return super.getStackTrace();
        }
    }

    @Test
    void requestAttemptsEveryInterruptWhileAllRefusalMonitorsAreHeld() throws Exception {
        // Three distinct runtime types let the handler distinguish each refusal.
        List<Refusal> refusals = List.of(
                new Refusal("[private-0260] first") {},
                new Refusal("[private-0260] second") {},
                new Refusal("[private-0260] third") {});
        List<Throwable> existingEntries = List.of(
                new IllegalStateException("[private-0260] first existing entry"),
                new IllegalStateException("[private-0260] second existing entry"),
                new IllegalStateException("[private-0260] third existing entry"));
        for (int i = 0; i < refusals.size(); i++) {
            refusals.get(i).addSuppressed(existingEntries.get(i));
        }

        CountDownLatch started = new CountDownLatch(refusals.size());
        CountDownLatch attempted = new CountDownLatch(refusals.size());
        CountDownLatch releaseWorkers = new CountDownLatch(1);
        AtomicReference<Error> firstAttempt = new AtomicReference<>();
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
                            firstAttempt.compareAndSet(null, refusal);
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

                List<LogRecord> warnings = new ArrayList<>();
                synchronized (refusals.get(0)) {
                    synchronized (refusals.get(1)) {
                        synchronized (refusals.get(2)) {
                            refuseInterrupts.set(true);
                            Future<Boolean> delivery = callers.submit(() -> {
                                Thread owner = Thread.currentThread();
                                try (RuntimeWarnings capture = RuntimeWarnings.listen(record -> {
                                    if (Thread.currentThread() == owner) {
                                        warnings.add(record);
                                    }
                                })) {
                                    return request.set(Boolean.TRUE);
                                }
                            });
                            assertTrue(
                                    attempted.await(WAIT_SECONDS, SECONDS),
                                    "All three workers must be reached while the error monitors are held");
                            assertEquals(Boolean.TRUE, delivery.get(WAIT_SECONDS, SECONDS));
                        }
                    }
                }

                Throwable primary = escaped.get(WAIT_SECONDS, SECONDS);
                assertTrue(
                        refusals.stream().anyMatch(refusal -> refusal == primary),
                        "The listener must escape with an original refusal");

                assertSame(firstAttempt.get(), primary);
                assertEquals(2, warnings.size());
                Pattern names = Pattern.compile(refusals.stream()
                        .map(refusal -> Pattern.quote(refusal.getClass().getName()))
                        .collect(Collectors.joining("|", "\\b(?:", ")\\b")));
                for (LogRecord warning : warnings) {
                    assertThat(warning.getThrown()).isNull();
                    if (warning.getParameters() != null) {
                        assertThat(warning.getParameters()).noneMatch(Throwable.class::isInstance);
                    }
                    String message = warning.getMessage();
                    assertThat(warning.getLoggerName()).startsWith("io.github.monadrome.parallelinscope.");
                    assertThat(message).doesNotContain("[private-0260]");
                    Matcher type = names.matcher(message);
                    assertTrue(type.find(), message);
                    assertFalse(type.find(), message);
                    assertThat(type.replaceAll(""))
                            .containsPattern(
                                    "(?i)\\b(?:cancel(?:s|led|ling|lation)?|interrupt(?:s|ed|ing|ion)?|abort(?:s|ed|ing)?|state[- ]listener)\\b");
                }
                for (int i = 0; i < refusals.size(); i++) {
                    Refusal refusal = refusals.get(i);
                    assertFalse(refusal.rendered.get(), "Cancellation must not render an application exception");
                    Throwable[] retained = refusal.getSuppressed();
                    assertEquals(1, retained.length);
                    assertSame(existingEntries.get(i), retained[0]);
                    assertThat(warnings)
                            .filteredOn(record -> record.getMessage()
                                    .contains(refusal.getClass().getName()))
                            .hasSize(refusal == primary ? 0 : 1);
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
