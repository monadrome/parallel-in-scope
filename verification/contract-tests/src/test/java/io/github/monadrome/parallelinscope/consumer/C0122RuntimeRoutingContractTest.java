package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertSame;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0122")
class C0122RuntimeRoutingContractTest extends RuntimeLookupFixture {
    @Test
    public void entriesRouteToBorrowedExecutorsThatRemainUsableAfterClose() throws Exception {
        try (ParRuntime runtime = buildRuntime()) {
            Thread sharedWorker = worker(shared);
            Thread otherWorker = worker(separate);
            assertSame(sharedWorker, mappedWorker(runtime.par(first)));
            assertSame(otherWorker, mappedWorker(runtime.par(other)));
            assertSame(sharedWorker, mappedWorker(runtime.par(alias)));
        }
        worker(shared);
        worker(separate);
    }

    private static Thread worker(ExecutorService executor) throws Exception {
        return executor.submit(Thread::currentThread).get(10, TimeUnit.SECONDS);
    }

    private static Thread mappedWorker(Par entry) {
        BatchOptions options = BatchOptions.timeout("lookup", Duration.ofSeconds(10));
        return entry.batch(options)
                .map(List.of(1), item -> Thread.currentThread())
                .runAll()
                .valuesOrThrow()
                .get(0);
    }
}
