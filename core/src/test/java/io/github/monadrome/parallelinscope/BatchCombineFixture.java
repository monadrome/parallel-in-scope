package io.github.monadrome.parallelinscope;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

final class BatchCombineFixture implements AutoCloseable {
    static final Duration LIMIT = Duration.ofSeconds(10);
    static final ImmutableList<Integer> INPUT = ImmutableList.of(0, 1, 2);
    static final ParId MAPPERS = ParId.of("map");
    static final ParId COMBINER = ParId.of("combine");
    final ManualClock clock = new ManualClock();
    final Handoff mapper = new Handoff();
    final Handoff combiner = new Handoff();
    final ParRuntime runtime = ParRuntime.builder()
            .register(MAPPERS, mapper)
            .register(COMBINER, combiner)
            .ticker(clock.ticker())
            .timeoutScheduler(clock.scheduler())
            .build();
    final Par map = runtime.par(MAPPERS);
    final Par combine = runtime.par(COMBINER);

    static final class Handoff extends ForwardingExecutorService {
        private final ExecutorService direct = MoreExecutors.newDirectExecutorService();
        final List<Runnable> commands = new ArrayList<>();
        Consumer<Runnable> action = Runnable::run;

        @Override
        protected ExecutorService delegate() {
            return direct;
        }

        @Override
        public void execute(Runnable command) {
            commands.add(command);
            action.accept(command);
        }
    }

    @Override
    public void close() {
        runtime.close();
        mapper.shutdownNow();
        combiner.shutdownNow();
    }
}
