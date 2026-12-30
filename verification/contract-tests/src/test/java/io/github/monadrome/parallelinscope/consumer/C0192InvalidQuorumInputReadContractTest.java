package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.DEADLINE_EXCEEDED;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.BatchStart;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.MappedBatch;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0192")
class C0192InvalidQuorumInputReadContractTest extends DeadlineScopeFixture {
    @Test
    void invalidRaceDeclarationRetainsAnUnreadMutableInputUntilConsumption() {
        AtomicInteger reads = new AtomicInteger();
        List<Integer> backing = new ArrayList<>();
        List<Integer> input = new AbstractList<Integer>() {
            @Override
            public Integer get(int index) {
                reads.incrementAndGet();
                return backing.get(index);
            }

            @Override
            public int size() {
                reads.incrementAndGet();
                return backing.size();
            }
        };
        BatchStart start = inline.batch("draft", LONG);
        assertThrows(IllegalArgumentException.class, () -> start.parallelism(0));
        MappedBatch<Integer> mapped = start.map(input, x -> x);
        assertThrows(IllegalStateException.class, () -> start.parallelism(1));
        assertThrows(IllegalArgumentException.class, () -> mapped.raceK(0));
        assertEquals(0, reads.get());
        backing.add(7);
        assertEquals(singletonList(7), mapped.raceK(1).winnerValuesOrThrow());
        assertThrows(IllegalStateException.class, mapped::runAll);
    }
}

/** Each contract gets its own runtime and borrowed executors. Drain precedes executor shutdown. */
abstract class DeadlineScopeFixture {
    static final Duration LONG = Duration.ofSeconds(30);
    static final Duration SHORT = Duration.ofMillis(350);
    static final Duration HUGE = Duration.ofSeconds(Long.MAX_VALUE);
    static final Duration GUARD = Duration.ofSeconds(6);
    static final ParId DIRECT = ParId.of("direct");
    static final ParId WORKER = ParId.of("worker");
    static final TaskKey<Integer> FIRST = TaskKey.named("first");
    static final TaskKey<Integer> SECOND = TaskKey.named("second");
    static final TaskKey<Integer> TOTAL = TaskKey.named("total");

    final ExecutorService direct = MoreExecutors.newDirectExecutorService();
    final ExecutorService workers = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "deadline-contract-worker");
        thread.setDaemon(true);
        return thread;
    });
    ParRuntime runtime;
    Par inline;

    @BeforeEach
    void open() {
        runtime = ParRuntime.builder()
                .register(DIRECT, direct)
                .register(WORKER, workers)
                .build();
        inline = runtime.par(DIRECT);
    }

    @AfterEach
    void release() throws InterruptedException {
        try {
            runtime.close();
            assertTrue(runtime.awaitQuiescence(GUARD));
        } finally {
            direct.shutdownNow();
            workers.shutdownNow();
        }
    }

    static void cancelled(ScopeTermination termination, CancellationReason.Kind reason) {
        assertEquals(ScopeTermination.Kind.CANCELLED, termination.kind());
        assertEquals(reason, termination.cancellationReason().kind());
        assertNull(termination.failureCause());
    }

    static void cancelled(ImmediateResult<?> result, CancellationReason.Kind reason) {
        assertNotNull(result);
        assertEquals(TaskTermination.Kind.CANCELLED, result.termination().kind());
        assertEquals(reason, result.cancellationReason().kind());
        assertNull(result.failureCause());
    }

    static <T> T bounded(Future<T> future) throws Exception {
        return future.get(GUARD.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    static void assertExpiredBeforeEntry(BatchRaceResult<Integer> race, AtomicInteger calls) {
        assertNotNull(race);
        cancelled(race.termination(), DEADLINE_EXCEEDED);
        assertEquals(0, calls.get());
        assertTrue(race.winnerIndices().isEmpty());
        assertThrows(CancellationException.class, race::winnerValuesOrThrow);
        assertEquals(3, race.results().size());
        for (ImmediateResult<Integer> candidate : race.results()) {
            cancelled(candidate, DEADLINE_EXCEEDED);
        }
    }

    static final class BrokenListener extends SimpleForwardingListenableFuture<Integer> {
        final AtomicInteger listeners = new AtomicInteger();
        final RejectedExecutionException problem = new RejectedExecutionException("listener");
        final SettableFuture<Integer> origin;

        BrokenListener() {
            this(SettableFuture.create());
        }

        private BrokenListener(SettableFuture<Integer> source) {
            super(source);
            origin = source;
        }

        @Override
        public void addListener(Runnable listener, Executor executor) {
            listeners.incrementAndGet();
            super.addListener(listener, executor);
            throw problem;
        }
    }
}
