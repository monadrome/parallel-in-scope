package demo.article;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

class C2_CachedVsFixedPoolTest {

    @Test
    void testFixedThreadPoolNestedParallelismDeadlocks() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier outerTasksStarted = new CyclicBarrier(2);

        try {
            // 屏障让两个外层任务先占满固定池，再各自提交子任务。
            Future<String> outer1 = pool.submit(() -> {
                outerTasksStarted.await(2, TimeUnit.SECONDS);
                Future<String> inner = pool.submit(() -> "inner-result");
                return inner.get(2, TimeUnit.SECONDS);
            });

            Future<String> outer2 = pool.submit(() -> {
                outerTasksStarted.await(2, TimeUnit.SECONDS);
                Future<String> inner = pool.submit(() -> "inner-result");
                return inner.get(2, TimeUnit.SECONDS);
            });

            // 一个外层任务超时后会腾出线程，另一个子任务可能来得及完成。
            boolean anyFailed = false;
            try {
                outer1.get(5, TimeUnit.SECONDS);
            } catch (ExecutionException e) {
                assertThat(e).hasCauseInstanceOf(TimeoutException.class);
                anyFailed = true;
            }
            try {
                outer2.get(5, TimeUnit.SECONDS);
            } catch (ExecutionException e) {
                assertThat(e).hasCauseInstanceOf(TimeoutException.class);
                anyFailed = true;
            }
            assertThat(anyFailed).as("At least one outer task should deadlock").isTrue();

        } finally {
            pool.shutdownNow();
        }
    }

    /** 缓存池用 SynchronousQueue 交接任务，没有空闲线程接手时可增开线程。 */
    @Test
    void testCachedThreadPoolNestedParallelismNoDeadlock() {
        ExecutorService pool = Executors.newCachedThreadPool();

        try {
            Future<String> outer1 = pool.submit(() -> {
                Future<String> inner = pool.submit(() -> "inner-result");
                return inner.get(5, TimeUnit.SECONDS);
            });

            Future<String> outer2 = pool.submit(() -> {
                Future<String> inner = pool.submit(() -> "inner-result");
                return inner.get(5, TimeUnit.SECONDS);
            });

            assertThatCode(() -> {
                        String result1 = outer1.get(10, TimeUnit.SECONDS);
                        String result2 = outer2.get(10, TimeUnit.SECONDS);
                        assertThat(result1).isEqualTo("inner-result");
                        assertThat(result2).isEqualTo("inner-result");
                    })
                    .doesNotThrowAnyException();

        } finally {
            pool.shutdownNow();
        }
    }
}
