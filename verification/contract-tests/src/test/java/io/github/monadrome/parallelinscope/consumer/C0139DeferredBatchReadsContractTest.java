package io.github.monadrome.parallelinscope.consumer;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.CombinedBatch;
import io.github.monadrome.parallelinscope.MappedBatch;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.time.Duration;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0139")
class C0139DeferredBatchReadsContractTest extends ScopedBatchFixture {
    @Test
    void mapAndCombineLeaveInputsUntouchedUntilAdmission() throws Exception {
        runInRuntime((p, child, pool) -> deferred(p));
    }

    private static void deferred(Par p) {
        Inputs plain = new Inputs();
        AtomicInteger work = new AtomicInteger();
        MappedBatch<Integer> mapped = p.batch("plain", LIMIT).map(plain, n -> {
            work.incrementAndGet();
            return n + 1;
        });
        eq(0, plain.reads.get());
        eq(0, work.get());
        plain.data.add(1, 1);
        eq(Arrays.asList(9, 2, 4), mapped.runAll().valuesOrThrow());

        Inputs input = new Inputs();
        AtomicInteger calls = new AtomicInteger();
        CombinedBatch<Integer, Integer> combined = p.batch("combined", LIMIT)
                .map(input, n -> {
                    calls.incrementAndGet();
                    return n;
                })
                .combine(p, values -> {
                    calls.incrementAndGet();
                    return values.stream().mapToInt(Integer::intValue).sum();
                });
        eq(0, input.reads.get());
        eq(0, calls.get());
        input.data.set(1, 9);
        eq(17, combined.runAll().terminalValueOrThrow());
    }
}

// The suite gives each contract its own test class. These cases share one runtime setup.
abstract class ScopedBatchFixture {
    static final Duration LIMIT = Duration.ofSeconds(30);

    @FunctionalInterface
    interface Scenario {
        void run(Par p, Par child, ExecutorService pool) throws Exception;
    }

    static void runInRuntime(Scenario scenario) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(6);
        ExecutorService inline = MoreExecutors.newDirectExecutorService();
        ParId workers = ParId.of("workers");
        ParId direct = ParId.of("direct");
        try (ParRuntime runtime = ParRuntime.builder()
                .register(workers, pool)
                .register(direct, inline)
                .defaultPar(workers)
                .build()) {
            Par p = runtime.par(workers);
            Par child = runtime.par(direct);
            scenario.run(p, child, pool);
        } finally {
            inline.shutdownNow();
            pool.shutdownNow();
            check(inline.awaitTermination(10, TimeUnit.SECONDS), "inline termination");
            check(pool.awaitTermination(10, TimeUnit.SECONDS), "pool termination");
        }
    }

    static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    static void eq(Object expected, Object observed) {
        if (!Objects.equals(expected, observed))
            throw new AssertionError("expected " + expected + ", observed " + observed);
    }

    static void expect(Class<? extends RuntimeException> type, Runnable call) {
        try {
            call.run();
        } catch (RuntimeException ex) {
            if (type.isInstance(ex)) return;
            throw new AssertionError("expected " + type.getName(), ex);
        }
        throw new AssertionError("missing " + type.getName());
    }

    static final class Inputs extends AbstractCollection<Integer> {
        final List<Integer> data = new ArrayList<>(Arrays.asList(8, 3));
        final AtomicInteger reads = new AtomicInteger();

        @Override
        public int size() {
            reads.incrementAndGet();
            return data.size();
        }

        @Override
        public Iterator<Integer> iterator() {
            reads.incrementAndGet();
            return data.iterator();
        }
    }
}
