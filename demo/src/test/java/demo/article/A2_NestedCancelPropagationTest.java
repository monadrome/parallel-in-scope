package demo.article;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(value = 30, unit = TimeUnit.SECONDS)
class A2_NestedCancelPropagationTest {

    @Test
    void testVanillaOuterCancelDoesNotStopInnerTasks() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        AtomicInteger innerCompletedNormally = new AtomicInteger(0);
        CountDownLatch innerStarted = new CountDownLatch(3);
        CountDownLatch innerFinished = new CountDownLatch(3);

        try {
            Future<?> outer = pool.submit(() -> {
                List<Future<?>> innerFutures = new ArrayList<>();
                for (int i = 0; i < 3; i++) {
                    innerFutures.add(pool.submit(() -> {
                        innerStarted.countDown();
                        try {
                            Thread.sleep(2000);
                            innerCompletedNormally.incrementAndGet();
                        } catch (InterruptedException e) {
                            // 只有自然完成才会增加 innerCompletedNormally。
                        } finally {
                            innerFinished.countDown();
                        }
                    }));
                }
                try {
                    for (Future<?> f : innerFutures) {
                        f.get();
                    }
                } catch (Exception e) {
                    // 外层等待被中断，已提交的子任务仍能继续执行。
                }
            });

            innerStarted.await(2, TimeUnit.SECONDS);

            outer.cancel(true);

            boolean finished = innerFinished.await(5, TimeUnit.SECONDS);

            assertThat(finished).isTrue();
            assertThat(innerCompletedNormally.get()).isEqualTo(3);

        } finally {
            pool.shutdownNow();
        }
    }

    /** 内层批次继承外层截止时间，超时会中断仍在休眠的内层任务。 */
    @Test
    void testParNestedCancelPropagatesViaTimeout() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        ParRuntime config = ParRuntime.builder()
                .register(ParId.of("test-pool"), pool)
                .defaultPar(ParId.of("test-pool"))
                .build();
        Par par = config.defaultPar();
        AtomicInteger innerCompletedNormally = new AtomicInteger(0);
        CountDownLatch innerStarted = new CountDownLatch(6);

        try {
            BatchOptions outerOptions = BatchOptions.timeout("outer", java.time.Duration.ofMillis(500))
                    .parallelism(2);

            List<Integer> items = Arrays.asList(1, 2);

            TaskBatchResult<String> result = par.map(
                    items,
                    outerItem -> {
                        BatchOptions innerOptions =
                                BatchOptions.inheritTimeout("inner").parallelism(3);

                        List<Integer> innerItems = Arrays.asList(10, 20, 30);
                        TaskBatchResult<Integer> innerResult = par.map(
                                innerItems,
                                innerItem -> {
                                    innerStarted.countDown();
                                    try {
                                        Thread.sleep(5000);
                                        innerCompletedNormally.incrementAndGet();
                                        return innerItem * 2;
                                    } catch (InterruptedException e) {
                                        Thread.currentThread().interrupt();
                                        throw new RuntimeException("inner task interrupted", e);
                                    }
                                },
                                innerOptions);

                        for (int i = 0;
                                i
                                        < innerResult.results().stream()
                                                .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                                                .collect(java.util.stream.Collectors.toList())
                                                .size();
                                i++) {
                            try {
                                innerResult.results().stream()
                                        .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                                        .collect(java.util.stream.Collectors.toList())
                                        .get(i)
                                        .get();
                            } catch (Exception e) {
                                // 被取消或失败
                            }
                        }

                        return "done-" + outerItem;
                    },
                    outerOptions);

            innerStarted.await(3, TimeUnit.SECONDS);
            Thread.sleep(2000);

            assertThat(innerCompletedNormally.get()).isLessThan(6);

        } finally {
            pool.shutdownNow();
        }
    }
}
