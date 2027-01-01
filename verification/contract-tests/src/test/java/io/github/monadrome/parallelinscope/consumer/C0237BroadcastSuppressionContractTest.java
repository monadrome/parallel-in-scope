// CONTRACT-TDD-017 | C-09 | A broadcast preserves the first refusal and reports later refusals separately.
package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ForwardingListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("C-0237")
class C0237BroadcastSuppressionContractTest {
    @ParameterizedTest(name = "workers refuse with the same exception type = {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("The first refusal escapes and each later refusal has its own diagnostic")
    void firstRefusalOwnsLaterDistinctRefusalsWithoutFlatteningTheirHistory(boolean sameType) throws Exception {
        SettableFuture<Void> request = SettableFuture.create();
        CompletableFuture<Throwable> escaped = new CompletableFuture<>();
        ForwardingListenableFuture<Void> signal =
                new ForwardingListenableFuture.SimpleForwardingListenableFuture<Void>(request) {
                    @Override
                    public void addListener(Runnable listener, Executor delivery) {
                        super.addListener(
                                () -> {
                                    try {
                                        listener.run();
                                    } catch (Throwable failure) {
                                        escaped.complete(failure);
                                    }
                                },
                                delivery);
                    }
                };
        CountDownLatch entered = new CountDownLatch(3);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean refusing = new AtomicBoolean();
        AtomicInteger next = new AtomicInteger();
        List<Error> refusals = List.of(
                new AssertionError("[private-0237] first"),
                sameType ? new AssertionError("[private-0237] second") : new Error("[private-0237] second"),
                sameType ? new AssertionError("[private-0237] third") : new LinkageError("[private-0237] third"));
        List<Throwable> existing = List.of(
                new IllegalStateException("[private-0237] existing 1"),
                new IllegalStateException("[private-0237] existing 2"),
                new IllegalStateException("[private-0237] existing 3"));
        List<Error> attempts = new CopyOnWriteArrayList<>();
        List<Thread> deliveries = new CopyOnWriteArrayList<>();
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        ExecutorService workers = Executors.newFixedThreadPool(3, command -> {
            int number = next.incrementAndGet();
            if (number > refusals.size()) {
                return new Thread(command);
            }
            Error refusal = refusals.get(number - 1);
            refusal.addSuppressed(existing.get(number - 1));
            return new Thread(command, "refusing-" + number) {
                @Override
                public void interrupt() {
                    if (refusing.get()) {
                        attempts.add(refusal);
                        deliveries.add(Thread.currentThread());
                        throw refusal;
                    }
                    super.interrupt();
                }
            };
        });
        ExecutorService caller = Executors.newSingleThreadExecutor();
        ParId id = ParId.of("workers");

        try (ParRuntime runtime = ParRuntime.builder().register(id, workers).build()) {
            Future<TaskBatchResult<Integer>> invocation = caller.submit(() -> runtime.par(id)
                    .batch("broadcast", Duration.ofSeconds(30))
                    .cancelOn(signal)
                    .closeGrace(Duration.ofSeconds(5))
                    .map(Arrays.asList(1, 2, 3), value -> {
                        entered.countDown();
                        try {
                            if (!Uninterruptibles.awaitUninterruptibly(release, 20, TimeUnit.SECONDS)) {
                                throw new AssertionError("Worker release gate expired");
                            }
                        } catch (Throwable failure) {
                            workerFailure.compareAndSet(null, failure);
                            throw failure;
                        }
                        return value;
                    })
                    .runAll());

            assertTrue(entered.await(5, TimeUnit.SECONDS));
            refusing.set(true);
            try (BroadcastWarnings warnings = new BroadcastWarnings()) {
                assertTrue(request.set(null));
                Throwable primary = escaped.get(5, TimeUnit.SECONDS);
                assertEquals(3, attempts.size());
                assertEquals(3, deliveries.size());
                assertSame(Thread.currentThread(), deliveries.get(0));
                assertSame(deliveries.get(0), deliveries.get(1));
                assertSame(deliveries.get(0), deliveries.get(2));
                assertSame(attempts.get(0), primary);
                assertThat(attempts).containsExactlyInAnyOrderElementsOf(refusals);
                for (int i = 0; i < refusals.size(); i++) {
                    Throwable[] retained = refusals.get(i).getSuppressed();
                    assertEquals(1, retained.length);
                    assertSame(existing.get(i), retained[0]);
                }
                List<String> diagnostics = warnings.failureTypes(refusals);
                assertEquals(2, diagnostics.size());
                if (sameType) {
                    assertThat(diagnostics)
                            .containsExactly(AssertionError.class.getName(), AssertionError.class.getName());
                } else {
                    assertThat(diagnostics).doesNotContain(primary.getClass().getName());
                }
                assertThat(diagnostics)
                        .containsExactlyInAnyOrder(
                                attempts.get(1).getClass().getName(),
                                attempts.get(2).getClass().getName());
            } finally {
                refusing.set(false);
                release.countDown();
            }

            TaskBatchResult<Integer> result = invocation.get(8, TimeUnit.SECONDS);
            if (workerFailure.get() != null) {
                throw new AssertionError(workerFailure.get());
            }
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    result.termination().cancellationReason().kind());
            assertTrue(result.executionExitConfirmed());
        } finally {
            refusing.set(false);
            release.countDown();
            request.set(null);
            workers.shutdownNow();
            caller.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}

/** Capture synchronous delivery separately from cleanup warnings on the runtime's own thread. */
final class BroadcastWarnings extends Handler implements AutoCloseable {
    private final Thread delivering = Thread.currentThread();
    private final Logger logger = Logger.getLogger("io.github.monadrome.parallelinscope");
    private final List<LogRecord> records = new ArrayList<>();

    BroadcastWarnings() {
        logger.addHandler(this);
    }

    @Override
    public void publish(LogRecord record) {
        if (Thread.currentThread() == delivering && record.getLevel().intValue() >= Level.WARNING.intValue()) {
            records.add(record);
        }
    }

    List<String> failureTypes(List<? extends Throwable> refusals) {
        Pattern names = Pattern.compile(refusals.stream()
                .map(refusal -> Pattern.quote(refusal.getClass().getName()))
                .distinct()
                .collect(Collectors.joining("|", "\\b(?:", ")\\b")));
        List<String> types = new ArrayList<>();
        for (LogRecord record : records) {
            assertNull(record.getThrown());
            if (record.getParameters() != null) {
                assertThat(record.getParameters()).noneMatch(Throwable.class::isInstance);
            }
            String message = record.getMessage();
            assertThat(record.getLoggerName()).startsWith("io.github.monadrome.parallelinscope.");
            assertThat(message).doesNotContain("[private-");
            Matcher type = names.matcher(message);
            assertTrue(type.find(), message);
            types.add(type.group());
            assertFalse(type.find(), message);
            // Require an operation alongside the type without fixing the wording of the log.
            assertThat(type.replaceAll(""))
                    .containsPattern(
                            "(?i)\\b(?:cancel(?:s|led|ling|lation)?|interrupt(?:s|ed|ing|ion)?|abort(?:s|ed|ing)?|state[- ]listener)\\b");
        }
        return types;
    }

    @Override
    public void flush() {}

    @Override
    public void close() {
        logger.removeHandler(this);
    }
}
