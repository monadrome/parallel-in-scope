package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;

import com.alibaba.ttl.threadpool.TtlExecutors;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.Uninterruptibles;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

/** A blocked TTL registration warning must leave the same runtime free to finish a nested map. */
@Isolated
@Tag("C-0004")
class C0004OffThreadBlockingHandlerContractTest {

    @Test
    void diagnosticIsDeliveredOffThreadAndNeverBlocksCaller() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        ExecutorService caller = Executors.newSingleThreadExecutor();
        ParId id = ParId.of("ct013-entry");
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch built = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Thread> registering = new AtomicReference<>();
        AtomicReference<Thread> admitting = new AtomicReference<>();
        AtomicReference<Thread> publishing = new AtomicReference<>();
        BlockingQueue<LogRecord> delivered = new LinkedBlockingQueue<>();

        try (RuntimeWarnings capture = RuntimeWarnings.listen(record -> {
            publishing.set(Thread.currentThread());
            started.countDown();
            if (Uninterruptibles.awaitUninterruptibly(release, 30, TimeUnit.SECONDS)) {
                delivered.add(record);
            }
        })) {
            Future<TaskBatchResult<Integer>> submission = caller.submit(() -> {
                registering.set(Thread.currentThread());
                try (ParRuntime runtime = ParRuntime.builder()
                        .register(id, TtlExecutors.getTtlExecutorService(pool))
                        .build()) {
                    built.countDown();
                    assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
                    Par par = runtime.par(id);
                    TaskBatchResult<Integer> result = par.map(
                            List.of(1),
                            value -> {
                                // The outer worker admits the nested wait that creates the cycle.
                                admitting.set(Thread.currentThread());
                                return par.map(
                                                List.of(value),
                                                item -> {
                                                    assertThat(runtime.executorDependencyReport()
                                                                    .dependencies())
                                                            .hasSize(1);
                                                    return item;
                                                },
                                                BatchOptions.inheritTimeout("inner"))
                                        .valuesOrThrow()
                                        .get(0);
                            },
                            BatchOptions.timeout("outer", Duration.ofSeconds(30)));

                    ExecutorDependencyReport report = runtime.executorDependencyReport();
                    assertThat(report.dependencies()).singleElement().satisfies(edge -> {
                        assertThat(edge.from()).containsExactly(id);
                        assertThat(edge.to()).containsExactly(id);
                    });
                    assertThat(report.cyclicComponents())
                            .singleElement()
                            .satisfies(
                                    component -> assertThat(component.cycle()).containsExactly(ImmutableSet.of(id)));
                    return result;
                }
            });

            // Bound registration as well as execution while the handler is waiting for release.
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(registering.get()).isNotNull();
            assertThat(publishing.get()).isNotSameAs(registering.get());
            assertThat(built.await(3, TimeUnit.SECONDS)).isTrue();
            TaskBatchResult<Integer> result = submission.get(10, TimeUnit.SECONDS);
            assertThat(result.termination().successful()).isTrue();
            assertThat(result.valuesOrThrow()).containsExactly(1);
            assertThat(admitting.get()).isNotNull();
            assertThat(publishing.get()).isNotNull();
            assertThat(publishing.get()).isNotSameAs(admitting.get());
            assertThat(delivered).isEmpty();

            release.countDown();
            LogRecord record = delivered.poll(10, TimeUnit.SECONDS);
            assertThat(record).isNotNull();
            assertThat(record.getLevel()).isEqualTo(Level.WARNING);
            assertThat(record.getLoggerName()).isEqualTo(ParRuntime.class.getName());
            assertThat(record.getMessage()).contains(id.value(), "TTL");
            assertThat(delivered.poll(1, TimeUnit.SECONDS)).isNull();
        } finally {
            release.countDown();
            caller.shutdownNow();
            pool.shutdownNow();
        }
    }
}
