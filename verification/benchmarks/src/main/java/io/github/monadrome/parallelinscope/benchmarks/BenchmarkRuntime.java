package io.github.monadrome.parallelinscope.benchmarks;

import static com.google.common.base.Verify.verify;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

/** A trial shares its runtime and executor across callers. Both must drain before the next trial. */
@State(Scope.Benchmark)
public class BenchmarkRuntime {
    static final Duration TIMEOUT = Duration.ofSeconds(30);

    public enum Execution {
        DIRECT,
        FIXED
    }

    @Param
    public Execution execution;

    private ExecutorService executor;
    private Par worker;

    @Setup
    public void open() {
        executor = execution == Execution.DIRECT
                ? MoreExecutors.newDirectExecutorService()
                : Executors.newFixedThreadPool(4);
        ParId id = ParId.of("worker");
        worker = ParRuntime.builder().register(id, executor).build().par(id);
    }

    Par worker() {
        return worker;
    }

    @TearDown
    public void close() throws InterruptedException {
        drain(worker.runtime(), executor);
    }

    static void drain(ParRuntime runtime, ExecutorService executor) throws InterruptedException {
        try {
            runtime.close();
            verify(runtime.awaitQuiescence(TIMEOUT), "runtime did not drain");
        } finally {
            verify(MoreExecutors.shutdownAndAwaitTermination(executor, TIMEOUT), "executor did not stop");
        }
    }
}
