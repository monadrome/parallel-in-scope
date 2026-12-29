package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.alibaba.ttl.threadpool.TtlExecutors;
import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(20)
class RuntimeAdmissionPropertyTest {
    private static final ParId FIRST = ParId.of("Aa");
    private static final ParId SECOND = ParId.of("BB");
    private final ExecutorService direct = MoreExecutors.newDirectExecutorService();

    @AfterEach
    void shutdown() {
        direct.shutdownNow();
    }

    @Test
    @SuppressWarnings("ReferenceEquality") // The expected key relation is object identity.
    void executorKeysUseReferenceIdentityWithoutCallingUserEquality() {
        class Hostile extends ForwardingExecutorService {
            @Override
            protected ExecutorService delegate() {
                return direct;
            }

            @Override
            public boolean equals(Object other) {
                throw new AssertionError("user equals");
            }

            @Override
            public int hashCode() {
                throw new AssertionError("user hashCode");
            }
        }
        var first = new Hostile();
        var second = new Hostile();
        List<ExecutorService> inputs = List.of(first, second, first, direct, second);
        Set<ExecutorIdentity> keys = new HashSet<>();
        for (var a : inputs) {
            var key = new ExecutorIdentity(a);
            keys.add(key);
            for (var b : inputs) {
                var other = new ExecutorIdentity(b);
                assertThat(key.equals(other)).isEqualTo(a == b);
                if (a == b) assertThat(key.hashCode()).isEqualTo(other.hashCode());
            }
        }
        assertThat(keys).hasSize(3);
    }

    @Test
    @SuppressWarnings("ReferenceEquality") // Distinguish the supplied wrapper from its delegate.
    void policyInspectionUnwrapsTtlWhileSubmissionAndOwnershipUseTheSuppliedExecutor() {
        for (var policy : List.of(
                new ThreadPoolExecutor.AbortPolicy(),
                new ThreadPoolExecutor.CallerRunsPolicy(),
                new ThreadPoolExecutor.DiscardPolicy(),
                new ThreadPoolExecutor.DiscardOldestPolicy())) {
            var pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1), policy);
            try {
                for (ExecutorService supplied : List.of(pool, TtlExecutors.getTtlExecutorService(pool), direct)) {
                    var executor = new ExecutorRuntime(supplied);
                    assertThat(executor.submissionExecutor()).isSameAs(supplied);
                    assertThat(executor.identity().suppliedExecutor()).isSameAs(supplied);
                    assertThat(executor.introspectableExecutor()).isSameAs(supplied == direct ? direct : pool);
                    assertThat(executor.threadPoolBacked()).isEqualTo(supplied != direct);
                    var builder = ParRuntime.builder().register(FIRST, supplied).announcements(ignored -> {});
                    if (supplied != direct
                            && (policy instanceof ThreadPoolExecutor.DiscardPolicy
                                    || policy instanceof ThreadPoolExecutor.DiscardOldestPolicy)) {
                        assertThatIllegalArgumentException().isThrownBy(builder::build);
                    } else {
                        try (var runtime = builder.build()) {
                            assertThat(runtime.par(FIRST).executorRuntime().submissionExecutor())
                                    .isSameAs(supplied);
                        }
                    }
                    assertThat(supplied.isShutdown()).isFalse();
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void builderReuseFreezesNamesAndCountersButBorrowsTheSamePool() {
        for (ParId id : List.of(FIRST, SECOND)) {
            ParId extra = id.equals(FIRST) ? SECOND : FIRST;
            for (boolean configureFirst : List.of(false, true)) {
                var builder = ParRuntime.builder().recordStats();
                if (configureFirst) builder.defaultPar(id);
                builder.register(id, direct);
                if (!configureFirst) builder.defaultPar(id);
                assertThatIllegalArgumentException().isThrownBy(() -> builder.register(ParId.of(id.value()), direct));
                try (var first = builder.build();
                        var second = builder.register(extra, direct).build()) {
                    assertThat(first.pars()).containsOnlyKeys(id);
                    assertThat(second.pars()).containsOnlyKeys(id, extra);
                    assertThat(first.find(extra)).isEmpty();
                    assertThatIllegalArgumentException().isThrownBy(() -> first.par(extra));
                    assertThat(second.find(extra)).containsSame(second.par(extra));
                    assertThat(second.defaultPar()).isSameAs(second.par(id));
                    assertThat(second.par(extra).executorRuntime())
                            .isSameAs(second.par(id).executorRuntime());
                    first.defaultPar()
                            .batch("a", Duration.ofSeconds(10))
                            .map(List.of(1), i -> i)
                            .runAll()
                            .orThrow();
                    first.close();
                    assertThat(second.stats().completedScopes()).isZero();
                    for (int i = 0; i < 2; i++)
                        second.par(extra)
                                .batch("b", Duration.ofSeconds(10))
                                .map(List.of(1), x -> x)
                                .runAll()
                                .orThrow();
                    assertThat(first.stats().completedScopes()).isOne();
                    assertThat(second.stats().completedScopes()).isEqualTo(2);
                }
                assertThat(direct.isShutdown()).isFalse();
            }
        }
    }

    @Test
    void closeSeparatesCapturedWorkFromNewSubmissions() throws Exception {
        for (int repeats : new int[] {1, 2, 5}) {
            for (int size : new int[] {1, 2, 4}) {
                List<Runnable> commands = new ArrayList<>();
                List<Integer> executed = new ArrayList<>();
                ExecutorService queue = new ForwardingExecutorService() {
                    @Override
                    protected ExecutorService delegate() {
                        return direct;
                    }

                    @Override
                    public void execute(Runnable task) {
                        commands.add(task);
                    }
                };
                try (var runtime = ParRuntime.builder().register(FIRST, queue).build()) {
                    var par = runtime.par(FIRST);
                    var options = TaskOptions.timeout(Duration.ofMinutes(1));
                    List<TaskFuture<Boolean>> accepted = new ArrayList<>();
                    for (int i = 1; i <= size; i++) {
                        int position = i;
                        accepted.add(par.submit("accepted", () -> executed.add(position), options));
                    }
                    assertThat(commands).hasSize(size);
                    for (int i = 0; i < repeats; i++) runtime.close();
                    assertThatIllegalStateException()
                            .isThrownBy(() -> par.submit("late", () -> executed.add(-1), options));
                    assertThat(commands).hasSize(size);
                    List<Integer> expected = new ArrayList<>();
                    for (int index = size - 1; index >= 0; index--) {
                        assertThat(runtime.awaitQuiescence(Duration.ZERO)).isFalse();
                        assertThat(accepted.get(index).isDone()).isFalse();
                        commands.get(index).run();
                        expected.add(index + 1);
                        assertThat(Futures.getDone(accepted.get(index))).isTrue();
                        assertThat(executed)
                                .as("size=%s closes=%s", size, repeats)
                                .containsExactlyElementsOf(expected);
                    }
                    assertThat(runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
                    assertThat(queue.isShutdown()).isFalse();
                }
            }
        }
    }

    @Test
    void snapshotsCountOutstandingSignalsIndependentlyOfLogicalSettlement() throws Exception {
        for (int size : new int[] {1, 2, 4}) {
            for (boolean exitFirst : List.of(false, true)) {
                try (var runtime = ParRuntime.builder().build()) {
                    List<SettableFuture<Object>> results = new ArrayList<>();
                    List<ExecutionExitTracker> exits = new ArrayList<>();
                    for (int i = 0; i < size; i++) {
                        results.add(SettableFuture.create());
                        exits.add(ExecutionExitTracker.create(1));
                        int index = i;
                        runtime.whileOpen(() -> {
                            assertThat(runtime.snapshot().activeAdmissions()).isOne();
                            runtime.trackAdmission(results.get(index), exits.get(index));
                            return index;
                        });
                    }
                    var open = runtime.snapshot();
                    runtime.close();
                    for (int i = 0; i < size; i++) {
                        if (exitFirst) exits.get(i).release();
                        else results.get(i).cancel(false);
                        var midway = runtime.snapshot();
                        assertThat(midway.activeAdmissions()).isZero();
                        assertThat(midway.closed()).isTrue();
                        assertThat(midway.undrainedBatches()).isEqualTo(size - i - (exitFirst ? 0 : 1));
                        assertThat(midway.unexitedExecutionSignals()).isEqualTo(size - i - (exitFirst ? 1 : 0));
                        assertThat(runtime.awaitQuiescence(Duration.ZERO)).isFalse();
                        if (exitFirst) results.get(i).set(null);
                        else exits.get(i).release();
                    }
                    assertThat(runtime.awaitQuiescence(Duration.ZERO)).isTrue();
                    assertThat(open.closed()).isFalse();
                    assertThat(open.undrainedBatches()).isEqualTo(size);
                    assertThat(open.unexitedExecutionSignals()).isEqualTo(size);
                }
            }
        }
    }

    @Test
    @SuppressWarnings("NullAway") // Null must be rejected before consuming the interrupt.
    void quiescenceChecksTheArgumentThenTheCallerThenTheRuntime() throws Exception {
        try (var runtime = ParRuntime.builder().build()) {
            for (boolean closed : List.of(false, true)) {
                if (closed) runtime.close();
                for (Duration timeout :
                        List.of(Duration.ZERO, Duration.ofNanos(-1), Duration.ofSeconds(Long.MIN_VALUE))) {
                    assertThat(runtime.awaitQuiescence(timeout)).isEqualTo(closed);
                    // Only setting this caller's flag can check which operation consumes it.
                    Thread.currentThread().interrupt();
                    try {
                        assertThatNullPointerException().isThrownBy(() -> runtime.awaitQuiescence(null));
                        assertThat(Thread.currentThread().isInterrupted()).isTrue();
                        assertThatThrownBy(() -> runtime.awaitQuiescence(timeout))
                                .isInstanceOf(InterruptedException.class);
                        assertThat(Thread.currentThread().isInterrupted()).isFalse();
                    } finally {
                        Thread.interrupted();
                    }
                }
            }
        }
    }
}
