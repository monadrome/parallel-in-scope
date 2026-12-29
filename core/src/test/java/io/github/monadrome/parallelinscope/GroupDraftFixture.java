package io.github.monadrome.parallelinscope;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.util.concurrent.AbstractFuture;
import com.google.common.util.concurrent.MoreExecutors;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;

final class GroupDraftFixture implements AutoCloseable {
    static final Duration LIMIT = Duration.ofSeconds(10);
    static final ParId POOL = ParId.of("worker");
    static final TaskKey<Object> A = TaskKey.named("Aa");
    static final TaskKey<Object> B = TaskKey.named("BB");
    static final TaskKey<Object> END = TaskKey.named("end");
    final ManualClock clock = new ManualClock();
    final ExecutorService inline = MoreExecutors.newDirectExecutorService();
    final ParRuntime runtime = ParRuntime.builder()
            .recordScopeLifecycleMetrics()
            .ticker(clock.ticker())
            .timeoutScheduler(clock.scheduler())
            .register(POOL, inline)
            .build();
    final Par par = runtime.par(POOL);

    @Override
    public void close() {
        runtime.close();
        inline.shutdownNow();
    }

    static class Source extends AbstractFuture<Object> {
        int listeners;
        boolean refuse;
        final List<Boolean> cancellations = new ArrayList<>();

        @Override
        public void addListener(Runnable action, Executor executor) {
            listeners++;
            super.addListener(action, executor);
        }

        @Override
        public boolean cancel(boolean interrupt) {
            cancellations.add(interrupt);
            return !refuse && super.cancel(interrupt);
        }

        void succeed(Object value) {
            assertTrue(set(value));
        }

        void fail(Throwable cause) {
            assertTrue(setException(cause));
        }

        @Override
        public boolean equals(Object other) {
            throw new AssertionError("source compared");
        }

        @Override
        public int hashCode() {
            throw new AssertionError("source hashed");
        }
    }
}
