package io.github.monadrome.parallelinscope.consumer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.GroupStep;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeContext;
import io.github.monadrome.parallelinscope.ScopeLocal;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0153")
class C0153GroupHandoffRevocationContractTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Duration GRACE = Duration.ofMillis(100);
    private final ScopeLocal<Object> token = ScopeLocal.named("token");

    private static ParRuntime runtime(ExecutorService executor) {
        ParId id = ParId.of("worker");
        return ParRuntime.builder().register(id, executor).defaultPar(id).build();
    }

    @Test
    @DisplayName("CONTRACT-TDD-007 group cancels the first member and revokes its override on a handoff error")
    void groupHandoff() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        Object expected = new Object();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch returned = new CountDownLatch(1);
        CompletableFuture<Void> checked = new CompletableFuture<>();
        AtomicReference<ListenableFuture<?>> running = new AtomicReference<>();
        AtomicInteger submissions = new AtomicInteger();
        Error failure = new Error("rejection listener");

        ExecutorService executor = new ForwardingExecutorService() {
            @Override
            protected ExecutorService delegate() {
                return pool;
            }

            @Override
            public void execute(Runnable command) {
                // This fixture needs a listenable command so rejection can publish an escaping listener failure.
                assertThat(command).isInstanceOf(ListenableFuture.class);
                ListenableFuture<?> future = (ListenableFuture<?>) command;
                int order = submissions.incrementAndGet();
                if (order == 1) {
                    running.set(future);
                    pool.execute(command);
                    assertThat(Uninterruptibles.awaitUninterruptibly(entered, 5, SECONDS))
                            .isTrue();
                    return;
                }
                if (order == 2) {
                    future.addListener(
                            () -> {
                                throw failure;
                            },
                            Runnable::run);
                    throw new RejectedExecutionException("second handoff");
                }
                throw new AssertionError("unexpected extra submission");
            }
        };

        java.util.concurrent.Callable<Integer> reader = () -> {
            try {
                assertThat(token.get()).isSameAs(expected);
                entered.countDown();
                // The cancelled future cannot report a worker assertion. Keep the worker alive past the throw.
                assertThat(Uninterruptibles.awaitUninterruptibly(returned, 10, SECONDS))
                        .isTrue();
                assertThatThrownBy(token::get).isInstanceOf(IllegalStateException.class);
                assertThatThrownBy(token::find).isInstanceOf(IllegalStateException.class);
                assertThat(ScopeContext.capture().contains(token)).isFalse();
                checked.complete(null);
            } catch (Throwable problem) {
                checked.completeExceptionally(problem);
            } finally {
                entered.countDown();
            }
            return 1;
        };

        try (ParRuntime runtime = runtime(executor)) {
            Par par = runtime.defaultPar();
            try {
                TaskOptions options = TaskOptions.inheritTimeout().binding(token, expected);
                GroupStep draft = runtime.group("override", TIMEOUT)
                        .closeGrace(GRACE)
                        .revokeBindingsOnClose()
                        .binding(token, new Object())
                        .par(TaskKey.<Integer>named("one"), par, options, reader)
                        .par(TaskKey.<Integer>named("two"), par, options, reader);
                assertThatThrownBy(draft::runAll).isSameAs(failure);
                assertThat(java.util.Objects.requireNonNull(running.get()).isCancelled())
                        .isTrue();
            } finally {
                returned.countDown();
            }
            checked.get(5, SECONDS);
        } finally {
            returned.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(5, SECONDS)).isTrue();
        }
    }
}
