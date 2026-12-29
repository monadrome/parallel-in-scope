package io.github.monadrome.parallelinscope;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.util.concurrent.MoreExecutors;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;

final class GroupSettlementFixture implements AutoCloseable {
    static final Duration LIMIT = Duration.ofSeconds(10);
    static final ParId DIRECT = ParId.of("inline");
    static final List<TaskKey<Object>> KEYS = List.of(TaskKey.named("a"), TaskKey.named("b"), TaskKey.named("c"));
    static final TaskKey<Object> END = TaskKey.named("end");
    final ExecutorService inline = MoreExecutors.newDirectExecutorService();
    final ParRuntime runtime = ParRuntime.builder().register(DIRECT, inline).build();
    final Par par = runtime.par(DIRECT);

    @Override
    public void close() {
        runtime.close();
        inline.shutdownNow();
    }

    enum Event {
        SUCCESS,
        FAILURE,
        CANCEL
    }
}
