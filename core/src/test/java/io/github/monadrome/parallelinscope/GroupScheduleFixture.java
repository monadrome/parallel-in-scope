package io.github.monadrome.parallelinscope;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

final class GroupScheduleFixture implements AutoCloseable {
    static final Duration LIMIT = Duration.ofNanos(100);
    static final ScopeLocal<String> USER = ScopeLocal.named("user");
    static final TaskKey<String> FIRST = TaskKey.named("first");
    static final TaskKey<String> SECOND = TaskKey.named("second");
    static final TaskKey<String> SOURCE = TaskKey.named("source");
    static final TaskKey<String> END = TaskKey.named("end");
    static final ParId DIRECT = ParId.of("direct");
    static final ParId QUEUE = ParId.of("queue");
    static final ParId REJECT = ParId.of("reject");
    final ManualClock clock = new ManualClock();
    private final ExecutorService executor = MoreExecutors.newDirectExecutorService();
    final List<Long> timers = new ArrayList<>();
    final List<ParId> handoffs = new ArrayList<>();
    final List<Runnable> commands = new ArrayList<>();
    final List<List<Long>> timersAtHandoff = new ArrayList<>();
    final AssertionError rejectedTimer = new AssertionError("timer registration");
    int rejectTimerAt;
    final ParRuntime runtime = ParRuntime.builder()
            .ticker(clock.ticker())
            .timeoutScheduler(scheduler())
            .register(DIRECT, recording(DIRECT))
            .register(QUEUE, recording(QUEUE))
            .register(REJECT, recording(REJECT))
            .build();
    final Par direct = runtime.par(DIRECT);
    final Par queued = runtime.par(QUEUE);
    final Par reject = runtime.par(REJECT);

    private ExecutorService recording(ParId id) {
        return new ForwardingExecutorService() {
            @Override
            protected ExecutorService delegate() {
                return executor;
            }

            @Override
            public void execute(Runnable command) {
                handoffs.add(id);
                timersAtHandoff.add(List.copyOf(timers));
                if (id.equals(REJECT)) {
                    throw new RejectedExecutionException("scripted rejection");
                }
                if (id.equals(QUEUE)) {
                    commands.add(command);
                } else {
                    command.run();
                }
            }
        };
    }

    private ScheduledExecutorService scheduler() {
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        when(scheduler.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
                .thenAnswer(call -> {
                    if (timers.size() + 1 == rejectTimerAt) {
                        throw rejectedTimer;
                    }
                    Runnable action = call.getArgument(0);
                    long delay = call.getArgument(1);
                    TimeUnit unit = call.getArgument(2);
                    timers.add(clock.read() + unit.toNanos(delay));
                    return clock.scheduler().schedule(action, delay, unit);
                });
        return scheduler;
    }

    @Override
    public void close() {
        runtime.close();
        executor.shutdownNow();
    }

    static TaskOptions budget(int nanos) {
        if (nanos == 0) {
            return TaskOptions.inheritTimeout();
        }
        return TaskOptions.timeout(nanos < 0 ? Duration.ofSeconds(Long.MAX_VALUE) : Duration.ofNanos(nanos));
    }
}
