package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.google.common.util.concurrent.ListenableFuture;
import io.github.monadrome.parallelinscope.GroupStep;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** A closed runtime rejects the mixed group before user work and requests interruption of its adopted source. */
@Tag("C-0077")
class C0077ClosedAdmissionContractTest extends AdoptedSourceFixture {

    @Test
    @DisplayName("CONTRACT-TDD-001 closed runtime admission failure cancels adopted source")
    void candidate001_closedRuntimeAdmissionFailureCancelsAdoptedSource() {
        ParRuntime rt = newRuntime();
        Par par = rt.defaultPar();
        TaskKey<String> adoptedKey = TaskKey.named("adopted");
        ManualFuture<String> adopted = new ManualFuture<>();
        AtomicBoolean userCodeRan = new AtomicBoolean(false);

        GroupStep step = rt.group("closed-runtime", Duration.ofSeconds(5))
                .adopt(adoptedKey, adopted)
                .par(TaskKey.named("user-code"), par, () -> {
                    userCodeRan.set(true);
                    return "ran";
                });

        rt.close();
        Throwable thrown = catchThrowable(() -> step.runAll());

        assertThat(thrown).isNotNull();
        assertThat(userCodeRan).isFalse();
        assertThat(adopted.cancelCalls()).isGreaterThan(0);
        assertThat(adopted.lastCancelMayInterruptIfRunning()).isTrue();
        assertThat(adopted.isCancelled()).isTrue();
        assertThat(Arrays.asList(thrown.getSuppressed())).doesNotContain(thrown);
    }
}

/** Each group uses a fresh caller-owned executor and source observations independent of runtime internals. */
abstract class AdoptedSourceFixture {
    private ParRuntime runtime;
    private ExecutorService executor;

    final ParRuntime newRuntime() {
        executor = Executors.newFixedThreadPool(4, runnable -> {
            Thread thread = new Thread(runnable, "contract-probe");
            thread.setDaemon(true);
            return thread;
        });
        runtime = ParRuntime.builder()
                .register(ParId.of("main"), executor)
                .defaultPar(ParId.of("main"))
                .build();
        return runtime;
    }

    @AfterEach
    void cleanUp() {
        if (runtime != null && !runtime.closed()) {
            runtime.close();
        }
        if (executor != null) {
            executor.shutdownNow();
            try {
                executor.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Records every request, even if a previous cancellation already completed the future. */
    static final class ManualFuture<T> implements ListenableFuture<T> {
        private final CountDownLatch done = new CountDownLatch(1);
        private final AtomicBoolean finished = new AtomicBoolean(false);
        private final CopyOnWriteArrayList<ListenerRegistration> listeners = new CopyOnWriteArrayList<>();
        private final AtomicInteger addListenerAttempts = new AtomicInteger();
        private final AtomicInteger cancelCalls = new AtomicInteger();
        private final AtomicBoolean lastCancelMayInterrupt = new AtomicBoolean(false);

        private volatile T value;
        private volatile boolean cancelled;
        private volatile Throwable firstAddListenerFailure;
        private volatile boolean rejectCancellation;
        private volatile Throwable cancelFailure;

        void failFirstAddListener(Throwable failure) {
            this.firstAddListenerFailure = failure;
        }

        void rejectCancellation(boolean reject) {
            this.rejectCancellation = reject;
        }

        void failCancel(Throwable failure) {
            this.cancelFailure = failure;
        }

        int addListenerAttempts() {
            return addListenerAttempts.get();
        }

        int cancelCalls() {
            return cancelCalls.get();
        }

        boolean lastCancelMayInterruptIfRunning() {
            return lastCancelMayInterrupt.get();
        }

        @Override
        public void addListener(Runnable listener, Executor executor) {
            if (listener == null) {
                throw new NullPointerException("listener");
            }
            if (executor == null) {
                throw new NullPointerException("executor");
            }
            int attempt = addListenerAttempts.getAndIncrement();
            Throwable configuredFailure = firstAddListenerFailure;
            if (configuredFailure != null && attempt == 0) {
                throw asRuntimeException(configuredFailure);
            }
            ListenerRegistration registration = new ListenerRegistration(listener, executor);
            if (isDone()) {
                registration.fire();
                return;
            }
            listeners.add(registration);
            if (isDone() && listeners.remove(registration)) {
                registration.fire();
            }
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            cancelCalls.incrementAndGet();
            lastCancelMayInterrupt.set(mayInterruptIfRunning);
            Throwable configuredFailure = cancelFailure;
            if (configuredFailure != null) {
                throw asRuntimeException(configuredFailure);
            }
            if (rejectCancellation) {
                return false;
            }
            if (!finished.compareAndSet(false, true)) {
                return false;
            }
            cancelled = true;
            done.countDown();
            fireListeners();
            return true;
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public boolean isDone() {
            return done.getCount() == 0L;
        }

        @Override
        public T get() throws InterruptedException, ExecutionException {
            done.await();
            return resolve();
        }

        @Override
        public T get(long timeout, TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
            if (!done.await(timeout, unit)) {
                throw new TimeoutException();
            }
            return resolve();
        }

        boolean complete(T value) {
            if (!finished.compareAndSet(false, true)) {
                return false;
            }
            this.value = value;
            done.countDown();
            fireListeners();
            return true;
        }

        private T resolve() {
            if (cancelled) {
                throw new CancellationException();
            }
            return value;
        }

        private void fireListeners() {
            for (ListenerRegistration registration : listeners) {
                if (listeners.remove(registration)) {
                    registration.fire();
                }
            }
        }

        private static RuntimeException asRuntimeException(Throwable failure) {
            if (failure instanceof RuntimeException) {
                return (RuntimeException) failure;
            }
            if (failure instanceof Error) {
                throw (Error) failure;
            }
            return new RuntimeException(failure);
        }

        private final class ListenerRegistration {
            private final Runnable listener;
            private final Executor executor;

            private ListenerRegistration(Runnable listener, Executor executor) {
                this.listener = listener;
                this.executor = executor;
            }

            private void fire() {
                executor.execute(listener);
            }
        }
    }
}
