package io.github.monadrome.parallelinscope;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.util.concurrent.MoreExecutors;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class ContextReplayFixture implements AutoCloseable {
    static final Duration LIMIT = Duration.ofSeconds(10);
    static final ParId DIRECT = ParId.of("direct");
    static final ScopeLocal<String> TENANT = ScopeLocal.named("tenant");
    static final TaskKey<String> READ = TaskKey.named("read");
    final ManualClock clock = new ManualClock();
    final ExecutorService inline = MoreExecutors.newDirectExecutorService();
    final ExecutorService worker = Executors.newSingleThreadExecutor();
    final ParRuntime runtime = ParRuntime.builder()
            .ticker(clock.ticker())
            .timeoutScheduler(clock.scheduler())
            .register(DIRECT, inline)
            .build();
    final Par par = runtime.par(DIRECT);

    @Override
    public void close() {
        runtime.close();
        inline.shutdownNow();
        worker.shutdownNow();
    }
}
