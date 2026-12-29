package io.github.monadrome.parallelinscope;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

final class BatchQueueFixture implements AutoCloseable {
    static final ImmutableList<Integer> INPUT = ImmutableList.of(0, 1, 2, 3, 4);
    static final Duration LIMIT = Duration.ofSeconds(30);
    static final BatchOptions OPTIONS = BatchOptions.timeout("window", LIMIT);
    static final ParId ID = ParId.of("queue");
    final ManualClock clock = new ManualClock();
    final QueueExecutor queue = new QueueExecutor();
    final ParRuntime runtime = ParRuntime.builder()
            .register(ID, queue)
            .ticker(clock.ticker())
            .timeoutScheduler(clock.scheduler())
            .build();
    final Par par = runtime.par(ID);

    @Override
    public void close() {
        runtime.close();
        queue.shutdownNow();
    }

    static final class QueueExecutor extends ForwardingExecutorService {
        private final ExecutorService direct = MoreExecutors.newDirectExecutorService();
        final List<Runnable> accepted = new ArrayList<>();
        int attempts;
        int rejectAt = -1;
        Throwable rejection = new RejectedExecutionException();

        @Override
        protected ExecutorService delegate() {
            return direct;
        }

        @Override
        public void execute(Runnable command) {
            if (attempts++ == rejectAt) {
                PreparedStates.throwUnchecked(rejection);
            }
            accepted.add(command);
        }

        void reset() {
            accepted.clear();
            attempts = 0;
        }
    }
}
