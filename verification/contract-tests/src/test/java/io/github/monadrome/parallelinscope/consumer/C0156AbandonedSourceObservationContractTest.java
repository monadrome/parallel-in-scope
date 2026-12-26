package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.GroupStart;
import io.github.monadrome.parallelinscope.GroupStep;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0156")
class C0156AbandonedSourceObservationContractTest extends AbandonedSourceFixture {
    @Test
    @DisplayName("CONTRACT-TDD-015 Abandoned source keeps runtime live through a rejected listener")
    void retryObservationUntilSourceSettles() throws InterruptedException {
        SettableFuture<String> pending = SettableFuture.create();
        AtomicBoolean cancellationAttempted = new AtomicBoolean();
        AtomicInteger registrations = new AtomicInteger();
        ListenableFuture<String> source = new SimpleForwardingListenableFuture<String>(pending) {
            @Override
            public boolean cancel(boolean interrupt) {
                cancellationAttempted.set(true);
                return false;
            }

            @Override
            public void addListener(Runnable listener, Executor executor) {
                if (registrations.incrementAndGet() == 1) {
                    throw new RejectedExecutionException("first observation");
                }
                super.addListener(listener, executor);
            }
        };
        try {
            GroupStep group = failingStart().adopt(TaskKey.named("pending"), source);
            assertThatThrownBy(group::runAll).isSameAs(startup);
            runtime.close();
            assertThat(runtime.awaitQuiescence(Duration.ofMillis(100))).isFalse();
            assertThat(cancellationAttempted.get()).isTrue();
            assertThat(registrations.get()).isGreaterThanOrEqualTo(2);
        } finally {
            pending.set("settled");
        }
        assertThat(runtime.awaitQuiescence(Duration.ofSeconds(5))).isTrue();
    }
}

// Both cases fail signal registration after preparation and before any source connects.
abstract class AbandonedSourceFixture {
    private final ExecutorService workers = Executors.newSingleThreadExecutor();
    private final ParId id = ParId.of("worker");
    final ParRuntime runtime =
            ParRuntime.builder().register(id, workers).defaultPar(id).build();
    final IllegalStateException startup = new IllegalStateException("signal registration");

    final GroupStart failingStart() {
        ListenableFuture<Void> signal = new SimpleForwardingListenableFuture<Void>(SettableFuture.create()) {
            @Override
            public void addListener(Runnable listener, Executor executor) {
                throw startup;
            }
        };
        return runtime.group("abandon", Duration.ofSeconds(30))
                .closeGrace(Duration.ofMillis(50))
                .cancelOn(signal);
    }

    @AfterEach
    void closeResources() {
        try {
            if (!runtime.closed()) {
                runtime.close();
            }
        } finally {
            workers.shutdownNow();
        }
    }
}
