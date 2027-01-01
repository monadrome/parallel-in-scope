package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.common.util.concurrent.ListenableFuture;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0261")
class C0261RegistrationRefusalSignalOwnershipContractTest {
    @Test
    void listenerRegistrationFailureEscapesWithoutStartingBatchOrCancellingSignal() {
        AtomicInteger submissions = new AtomicInteger();
        ExecutorService executor =
                new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>()) {
                    @Override
                    public void execute(Runnable command) {
                        submissions.incrementAndGet();
                        super.execute(command);
                    }
                };
        ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("worker"), executor)
                .defaultPar(ParId.of("worker"))
                .build();
        try {
            RuntimeException registrationFailure = new RuntimeException("registration");
            AtomicInteger signalCancelCalls = new AtomicInteger();
            AtomicInteger mapperCalls = new AtomicInteger();

            ListenableFuture<Object> signal = new ListenableFuture<Object>() {
                @Override
                public void addListener(Runnable listener, Executor listenerExecutor) {
                    throw registrationFailure;
                }

                @Override
                public boolean cancel(boolean mayInterruptIfRunning) {
                    signalCancelCalls.incrementAndGet();
                    return false;
                }

                @Override
                public boolean isCancelled() {
                    return false;
                }

                @Override
                public boolean isDone() {
                    return false;
                }

                @Override
                public Object get() throws InterruptedException, ExecutionException {
                    throw new UnsupportedOperationException();
                }

                @Override
                public Object get(long timeout, TimeUnit unit) throws InterruptedException, ExecutionException {
                    throw new UnsupportedOperationException();
                }
            };

            RuntimeException thrown = assertThrows(
                    RuntimeException.class,
                    () -> runtime.defaultPar()
                            .batch("registration-failure", Duration.ofSeconds(5))
                            .cancelOn(signal)
                            .map(Collections.singletonList(1), ignored -> {
                                mapperCalls.incrementAndGet();
                                return "unexpected";
                            })
                            .runAll());

            assertSame(registrationFailure, thrown);
            assertEquals(0, submissions.get());
            assertEquals(0, mapperCalls.get());
            assertEquals(0, signalCancelCalls.get());
        } finally {
            runtime.close();
            executor.shutdownNow();
        }
    }
}
