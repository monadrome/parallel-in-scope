package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;

import com.alibaba.ttl.TtlUnwrap;
import com.alibaba.ttl.threadpool.TtlExecutors;
import com.google.common.util.concurrent.MoreExecutors;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** The combine guard can still recognize physical pools independently of queue behavior. */
class ExecutorRuntimeTest {

    @Test
    void arbitraryDecoratorsRemainOpaqueToTheCombineGuard() {
        ExecutorService single = Executors.newSingleThreadExecutor();
        ExecutorService decorated = MoreExecutors.listeningDecorator(Executors.newFixedThreadPool(2));
        try {
            assertThat(new ExecutorRuntime(single).threadPoolBacked()).isFalse();
            assertThat(new ExecutorRuntime(decorated).threadPoolBacked()).isFalse();
        } finally {
            single.shutdownNow();
            decorated.shutdownNow();
        }
    }

    @Test
    void ttlWrappedPoolIsReadThroughWhileItsIdentityStaysOnTheRegisteredObject() {
        // The combine guard looks through TTL. Identity stays on the object the user supplied.
        ThreadPoolExecutor physical =
                new ThreadPoolExecutor(1, 4, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(8));
        ExecutorService wrapped = TtlExecutors.getTtlExecutorService(physical);
        try {
            assertThat(TtlUnwrap.isWrapper(wrapped)).isTrue();

            ExecutorRuntime runtime = new ExecutorRuntime(wrapped);

            assertThat(runtime.submissionExecutor()).isSameAs(wrapped);
            assertThat(runtime.introspectableExecutor()).isSameAs(physical);
            assertThat(runtime.identity().suppliedExecutor()).isSameAs(wrapped);
            assertThat(runtime.threadPoolBacked()).isTrue();
            assertThat(runtime.identity()).isNotEqualTo(new ExecutorRuntime(physical).identity());
        } finally {
            physical.shutdownNow();
        }
    }
}
