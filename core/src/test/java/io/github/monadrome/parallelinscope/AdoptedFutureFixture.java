package io.github.monadrome.parallelinscope;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;

final class AdoptedFutureFixture implements AutoCloseable {
    static final Duration LIMIT = Duration.ofSeconds(10);
    static final ParId DIRECT = ParId.of("direct");
    static final TaskKey<Object> A = TaskKey.named("a");
    static final TaskKey<Object> B = TaskKey.named("b");
    static final TaskKey<Object> C = TaskKey.named("c");
    final ExecutorService inline = MoreExecutors.newDirectExecutorService();
    final ParRuntime runtime = ParRuntime.builder().register(DIRECT, inline).build();
    final Par par = runtime.par(DIRECT);

    @Override
    public void close() {
        runtime.close();
        inline.shutdownNow();
    }

    static class Source extends SimpleForwardingListenableFuture<Object> {
        final SettableFuture<Object> producer;
        final List<Boolean> cancellations = new ArrayList<>();
        boolean refuse;

        Source() {
            this(SettableFuture.create());
        }

        Source(SettableFuture<Object> producer) {
            super(producer);
            this.producer = producer;
        }

        @Override
        public boolean cancel(boolean interrupt) {
            cancellations.add(interrupt);
            return !refuse && super.cancel(interrupt);
        }
    }
}
