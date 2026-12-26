package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.time.Duration;
import java.util.AbstractCollection;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Tag("C-0110")
class C0110MapSnapshotGrowthContractTest extends BatchSnapshotFixture {
    @Test
    void snap01MapGrowsAfterTransientZero() {
        Object a = new Object();
        Object b = new Object();
        var input = changing(List.of(a), List.of(), List.of(b, a, b));
        var result = par.batch(options).map(input, value -> value).runAll();
        assertThat(result.valuesOrThrow()).containsExactly(b, a, b);
    }
}

/** Each scenario owns its runtime, direct executor and pending cancellation source. */
@Timeout(10)
abstract class BatchSnapshotFixture {
    private final ExecutorService executor = MoreExecutors.newDirectExecutorService();
    private final ParId id = ParId.of("snapshot");
    private final ParRuntime runtime =
            ParRuntime.builder().register(id, executor).defaultPar(id).build();
    final Par par = runtime.defaultPar();
    final AtomicInteger mappings = new AtomicInteger();
    final AtomicInteger combinations = new AtomicInteger();
    private final AtomicInteger subscriptions = new AtomicInteger();
    private final SettableFuture<Void> signal = SettableFuture.create();
    final BatchOptions options = BatchOptions.timeout("snapshot", Duration.ofSeconds(5))
            .parallelism(8)
            .cancelOn(new SimpleForwardingListenableFuture<Void>(signal) {
                @Override
                public void addListener(Runnable listener, Executor target) {
                    subscriptions.incrementAndGet();
                    super.addListener(listener, target);
                }
            });

    @AfterEach
    void close() {
        try {
            runtime.close();
        } finally {
            executor.shutdownNow();
        }
    }

    // Publish whole views at admission and traversal. AbstractCollection also routes array
    // copies and default spliterators through iterator(). Size probes never advance the view.
    static <T> Collection<T> changing(List<T> initial, List<T> afterCheck, List<T> copy) {
        return new AbstractCollection<T>() {
            private final AtomicReference<List<T>> view = new AtomicReference<>(initial);

            @Override
            public boolean isEmpty() {
                return view.getAndUpdate(v -> v == initial ? afterCheck : v).isEmpty();
            }

            @Override
            public int size() {
                return view.get().size();
            }

            @Override
            public Iterator<T> iterator() {
                view.set(copy);
                return copy.iterator();
            }
        };
    }

    static <T> Collection<T> changing(List<T> initial, List<T> copy) {
        return changing(initial, initial, copy);
    }

    Integer map(Integer value) {
        mappings.incrementAndGet();
        return value;
    }

    List<Integer> combine(List<Integer> values) {
        combinations.incrementAndGet();
        return List.copyOf(values);
    }

    void assertSkipped() {
        assertThat(subscriptions.get()).isZero();
        assertThat(mappings.get()).isZero();
        assertThat(combinations.get()).isZero();
    }

    void assertEmptyMap(Collection<Integer> input) {
        var result = par.batch(options).map(input, this::map).runAll();
        assertThat(result.termination().successful()).isTrue();
        assertThat(result.valuesOrThrow()).isEmpty();
        assertSkipped();
    }
}
