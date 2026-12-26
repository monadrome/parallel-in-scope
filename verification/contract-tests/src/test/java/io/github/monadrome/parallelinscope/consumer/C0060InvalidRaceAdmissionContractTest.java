package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ForwardingListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Invalid arguments leave the supplied cancellation source untouched and the mapper unentered. */
@Tag("C-0060")
class C0060InvalidRaceAdmissionContractTest extends RaceAndBatchFixture {

    @Test
    void rc01InvalidRaceRejectsBeforeSourceSubscriptionOrCandidateExecution() {
        withPar(par -> {
            AtomicInteger subscriptions = new AtomicInteger();
            AtomicInteger calls = new AtomicInteger();
            SettableFuture<Void> signal = SettableFuture.create();
            ForwardingListenableFuture.SimpleForwardingListenableFuture<Void> source =
                    new ForwardingListenableFuture.SimpleForwardingListenableFuture<Void>(signal) {
                        @Override
                        public void addListener(Runnable listener, Executor executor) {
                            subscriptions.incrementAndGet();
                            super.addListener(listener, executor);
                        }
                    };
            BatchOptions opts = options(1).cancelOn(source);
            List<Integer> one = Collections.singletonList(1);
            Function<Integer, Integer> count = x -> calls.incrementAndGet();
            try {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> par.batch(opts).map(one, count).raceK(0));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> par.batch(opts).map(one, count).raceK(2));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> par.batch(opts).map(null, count).raceK(1));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> par.batch(opts)
                                .map(Collections.<Integer>emptyList(), count)
                                .raceK(1));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> par.batch(opts.joinPolicy(JoinPolicy.AWAIT_ALL))
                                .map(one, count)
                                .raceK(1));
                assertEquals(0, subscriptions.get());
                assertEquals(0, calls.get());
                assertThrows(
                        NullPointerException.class,
                        () -> par.batch(options(1))
                                .map(Collections.singletonList((Integer) null), count)
                                .raceK(1));
            } finally {
                signal.cancel(false);
            }
        });
    }
}

/** Each check owns its runtime and worker pool and bounds execution and shutdown. */
abstract class RaceAndBatchFixture {
    private static final Duration GUARD = Duration.ofSeconds(20);

    interface Scenario {
        void run(Par par) throws Exception;
    }

    static void withPar(Scenario scenario) {
        assertTimeoutPreemptively(GUARD, () -> {
            ExecutorService workers = Executors.newFixedThreadPool(2, runnable -> {
                Thread thread = new Thread(runnable, "releasecheck-worker");
                thread.setDaemon(true);
                return thread;
            });
            ParId id = ParId.of("releasecheck");
            try (ParRuntime runtime =
                    ParRuntime.builder().register(id, workers).defaultPar(id).build()) {
                scenario.run(runtime.defaultPar());
            } finally {
                workers.shutdownNow();
                assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
            }
        });
    }

    static BatchOptions options(int parallelism) {
        return BatchOptions.timeout("releasecheck", Duration.ofSeconds(15))
                .joinPolicy(JoinPolicy.FAIL_FAST)
                .parallelism(parallelism)
                .closeGrace(Duration.ofSeconds(2));
    }
}
