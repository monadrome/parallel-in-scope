package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.alibaba.ttl.threadpool.TtlExecutors;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.Uninterruptibles;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

/** Nested admissions expose distinct dependencies without warning about executor topology. */
@Isolated
@Tag("C-0003")
class C0003ConcurrentFirstAdmissionsOnceContractTest {

    @Test
    @DisplayName("Concurrent first admissions record one self-loop and only TTL registration warns")
    void concurrentFirstAdmissionsStillWarnOnce() throws Exception {
        List<Integer> inputs = List.of(1, 2, 3, 4, 5, 6, 7, 8);
        CountDownLatch ready = new CountDownLatch(inputs.size());
        // Leave a worker free for nested work even when all eight callers are waiting.
        ExecutorService pool = Executors.newFixedThreadPool(inputs.size() + 1);
        ParId id = ParId.of("ct012-entry");
        ParId wrapper = ParId.of("ct012-ttl");
        BlockingQueue<LogRecord> warnings = new LinkedBlockingQueue<>();
        // A separate TTL registration supplies a positive control for the warning capture.
        try (RuntimeWarnings capture = RuntimeWarnings.listen(warnings::add);
                ParRuntime runtime = ParRuntime.builder()
                        .register(id, pool)
                        .register(wrapper, TtlExecutors.getTtlExecutorService(pool))
                        .build()) {
            Par par = runtime.par(id);
            TaskBatchResult<Integer> result = par.batch(BatchOptions.timeout("outer", Duration.ofSeconds(30))
                            .parallelism(inputs.size()))
                    .map(inputs, value -> {
                        ready.countDown();
                        assertThat(Uninterruptibles.awaitUninterruptibly(ready, 10, TimeUnit.SECONDS))
                                .isTrue();
                        return par.batch(BatchOptions.inheritTimeout("inner"))
                                .map(List.of(value), item -> item)
                                .runAll()
                                .valuesOrThrow()
                                .get(0);
                    })
                    .runAll();

            assertThat(result.valuesOrThrow()).containsExactlyElementsOf(inputs);
            ExecutorDependencyReport report = runtime.executorDependencyReport();
            assertThat(report.dependencies()).singleElement().satisfies(edge -> {
                assertThat(edge.from()).containsExactly(id);
                assertThat(edge.to()).containsExactly(id);
            });
            assertThat(report.cyclicComponents()).singleElement().satisfies(component -> {
                assertThat(component.members()).containsExactly(ImmutableSet.of(id));
                assertThat(component.cycle()).containsExactly(ImmutableSet.of(id));
            });
            LogRecord first = warnings.poll(10, TimeUnit.SECONDS);
            assertThat(first).isNotNull();
            assertThat(first.getLevel()).isEqualTo(Level.WARNING);
            assertThat(first.getLoggerName()).isEqualTo(ParRuntime.class.getName());
            assertThat(first.getMessage()).contains(wrapper.value(), "TTL");
            // Keep listening after all admissions return because warnings are delivered asynchronously.
            assertThat(warnings.poll(1, TimeUnit.SECONDS)).isNull();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void opaqueInlineAndHandoffExecutorsKeepTheirAssignedEdgesWithoutWarnings() throws Exception {
        ExecutorService opaque = Executors.newSingleThreadExecutor();
        ExecutorService inline = MoreExecutors.newDirectExecutorService();
        ExecutorService handoff = Executors.newCachedThreadPool();
        ParId a = ParId.of("opaque");
        ParId b = ParId.of("inline");
        ParId c = ParId.of("handoff");
        BlockingQueue<LogRecord> warnings = new LinkedBlockingQueue<>();
        try (RuntimeWarnings capture = RuntimeWarnings.listen(warnings::add);
                ParRuntime runtime = ParRuntime.builder()
                        .register(a, opaque)
                        .register(b, inline)
                        .register(c, handoff)
                        .build()) {
            // The inline task runs on A's worker, but its nested selection belongs to B.
            Function<Integer, Integer> selectHandoff = value -> runtime.par(c)
                    .batch(BatchOptions.inheritTimeout("leaf"))
                    .map(List.of(value), item -> item)
                    .runAll()
                    .valuesOrThrow()
                    .get(0);
            TaskBatchResult<Integer> result = runtime.par(a)
                    .batch(BatchOptions.timeout("outer", Duration.ofSeconds(30)))
                    .map(
                            List.of(1),
                            value -> runtime.par(b)
                                    .batch(BatchOptions.inheritTimeout("middle"))
                                    .map(List.of(value), selectHandoff)
                                    .runAll()
                                    .valuesOrThrow()
                                    .get(0))
                    .runAll();
            assertThat(result.valuesOrThrow()).containsExactly(1);
            ExecutorDependencyReport report = runtime.executorDependencyReport();
            assertThat(report.dependencies())
                    .extracting(ExecutorDependencyReport.Dependency::from, ExecutorDependencyReport.Dependency::to)
                    .containsExactlyInAnyOrder(
                            tuple(ImmutableSet.of(a), ImmutableSet.of(b)),
                            tuple(ImmutableSet.of(b), ImmutableSet.of(c)));
            assertThat(report.cyclicComponents()).isEmpty();

            // Start a separate request so the opaque worker can pick up the return edge.
            TaskBatchResult<Integer> closing = runtime.par(c)
                    .batch(BatchOptions.timeout("return", Duration.ofSeconds(30)))
                    .map(
                            List.of(2),
                            value -> runtime.par(a)
                                    .batch(BatchOptions.inheritTimeout("opaque-target"))
                                    .map(List.of(value), item -> item)
                                    .runAll()
                                    .valuesOrThrow()
                                    .get(0))
                    .runAll();
            assertThat(closing.valuesOrThrow()).containsExactly(2);
            ExecutorDependencyReport cycle = runtime.executorDependencyReport();
            assertThat(cycle.dependencies())
                    .extracting(ExecutorDependencyReport.Dependency::from, ExecutorDependencyReport.Dependency::to)
                    .containsExactlyInAnyOrder(
                            tuple(ImmutableSet.of(a), ImmutableSet.of(b)),
                            tuple(ImmutableSet.of(b), ImmutableSet.of(c)),
                            tuple(ImmutableSet.of(c), ImmutableSet.of(a)));
            assertThat(cycle.cyclicComponents()).singleElement().satisfies(component -> {
                assertThat(component.members())
                        .containsExactly(ImmutableSet.of(a), ImmutableSet.of(b), ImmutableSet.of(c));
                // The cycle can start at any member but must follow the directed edges.
                assertThat(component.cycle())
                        .isIn(
                                List.of(ImmutableSet.of(a), ImmutableSet.of(b), ImmutableSet.of(c)),
                                List.of(ImmutableSet.of(b), ImmutableSet.of(c), ImmutableSet.of(a)),
                                List.of(ImmutableSet.of(c), ImmutableSet.of(a), ImmutableSet.of(b)));
            });
            assertThat(report.dependencies()).hasSize(2);
            assertThat(report.cyclicComponents()).isEmpty();
            assertThat(warnings.poll(1, TimeUnit.SECONDS)).isNull();
        } finally {
            handoff.shutdownNow();
            inline.shutdownNow();
            opaque.shutdownNow();
        }
    }
}

/** Captures runtime diagnostics through the suite's JUL provider during one isolated test. */
final class RuntimeWarnings extends Handler implements AutoCloseable {
    private final Logger logger = Logger.getLogger("io.github.monadrome.parallelinscope");
    private final Consumer<LogRecord> onWarning;

    private RuntimeWarnings(Consumer<LogRecord> onWarning) {
        this.onWarning = onWarning;
    }

    static RuntimeWarnings listen(Consumer<LogRecord> onWarning) {
        RuntimeWarnings handler = new RuntimeWarnings(onWarning);
        handler.logger.addHandler(handler);
        return handler;
    }

    @Override
    public void publish(LogRecord record) {
        if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
            onWarning.accept(record);
        }
    }

    @Override
    public void flush() {}

    @Override
    public void close() {
        logger.removeHandler(this);
    }
}
