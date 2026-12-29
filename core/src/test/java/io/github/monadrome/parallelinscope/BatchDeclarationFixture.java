package io.github.monadrome.parallelinscope;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import java.time.Duration;
import java.util.AbstractCollection;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.function.Supplier;

final class BatchDeclarationFixture implements AutoCloseable {
    static final ParId ID = ParId.of("worker");
    static final Duration LIMIT = Duration.ofSeconds(10);
    static final ImmutableList<Integer> INPUT = ImmutableList.of(1, 2, 3);
    final ManualClock clock = new ManualClock();
    final ExecutorService direct = MoreExecutors.newDirectExecutorService();
    int handoffs;
    Runnable firstHandoff = () -> {};
    final ExecutorService worker = new ForwardingExecutorService() {
        @Override
        protected ExecutorService delegate() {
            return direct;
        }

        @Override
        public void execute(Runnable command) {
            if (handoffs++ == 0) {
                firstHandoff.run();
            }
            command.run();
        }
    };
    final ParRuntime runtime = ParRuntime.builder()
            .register(ID, worker)
            .ticker(clock.ticker())
            .timeoutScheduler(clock.scheduler())
            .build();
    final Par par = runtime.par(ID);

    @Override
    public void close() {
        runtime.close();
        worker.shutdownNow();
    }

    enum Terminal {
        ALL(ParRuntimeStats.Kind.BATCH),
        COMBINE(ParRuntimeStats.Kind.COMBINED_BATCH),
        RACE(ParRuntimeStats.Kind.RACE);

        final ParRuntimeStats.Kind kind;

        Terminal(ParRuntimeStats.Kind kind) {
            this.kind = kind;
        }

        <T> Supplier<List<T>> declare(Par par, MappedBatch<T> mapped, int k) {
            switch (this) {
                case COMBINE:
                    CombinedBatch<T, List<T>> combined = mapped.combine(par, values -> values);
                    return () -> combined.runAll().terminalValueOrThrow();
                case RACE:
                    return () -> mapped.raceK(k).winnerValuesOrThrow();
                default:
                    return () -> mapped.runAll().valuesOrThrow();
            }
        }
    }

    /** Its estimate and actual iteration can differ at admission. */
    static final class Input extends AbstractCollection<Integer> {
        final int estimate;
        final List<Integer> values;
        int reads;
        Runnable onRead = () -> {};
        Runnable onCopy = () -> {};

        Input(int estimate, List<Integer> values) {
            this.estimate = estimate;
            this.values = values;
        }

        @Override
        public int size() {
            read();
            return estimate;
        }

        @Override
        public boolean isEmpty() {
            read();
            return false;
        }

        private void read() {
            if (reads++ == 0) {
                onRead.run();
            }
        }

        @Override
        public Iterator<Integer> iterator() {
            read();
            onCopy.run();
            return values.iterator();
        }
    }
}
