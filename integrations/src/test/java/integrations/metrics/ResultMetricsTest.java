package integrations.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.AbstractFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.micrometer.ResultMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(15)
class ResultMetricsTest {
    private enum Operation {
        READ
    }

    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final BatchOptions OPTIONS =
            BatchOptions.timeout("dynamic-name", TIMEOUT).parallelism(1);
    private static final ParId INLINE = ParId.of("inline");
    private static final ParId WORKER = ParId.of("worker");
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ExecutorService inline = MoreExecutors.newDirectExecutorService();
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ParRuntime runtime = ParRuntime.builder()
            .register(INLINE, inline)
            .register(WORKER, worker)
            .build();
    private final Par par = runtime.par(INLINE);

    @AfterEach
    void close() {
        runtime.close();
        worker.shutdownNow();
        inline.shutdownNow();
        registry.close();
    }

    private double count(String name, String... tags) {
        return registry.get(name).tag("operation", "read").tags(tags).counters().stream()
                .mapToDouble(Counter::count)
                .sum();
    }

    @Test
    void successfulRaceCountsBothUnconfirmedLosersUnderOneName() {
        ExecutorService pool = Executors.newFixedThreadPool(3);
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        try (ParRuntime racing = ParRuntime.builder().register(WORKER, pool).build()) {
            BatchRaceResult<Integer> race = racing.par(WORKER)
                    .raceK(
                            1,
                            Arrays.asList(1, 2, 3),
                            i -> {
                                if (i == 3) {
                                    assertThat(Uninterruptibles.awaitUninterruptibly(entered, 3, TimeUnit.SECONDS))
                                            .isTrue();
                                } else {
                                    entered.countDown();
                                    Uninterruptibles.awaitUninterruptibly(release);
                                }
                                return i;
                            },
                            BatchOptions.timeout("read", TIMEOUT).closeGrace(Duration.ZERO));
            assertThat(race.unexitedExecutions().values()).containsExactly(2);
            ResultMetrics.race(registry, Operation.READ).record(race);
            assertThat(count("pis.execution.exit.unconfirmed", "kind", "race")).isEqualTo(2);
            assertThat(count("pis.scope.results", "outcome", "success", "exit", "unconfirmed"))
                    .isEqualTo(1);
            assertThat(count("pis.task.results", "reason", "quorum_reached")).isEqualTo(2);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void quorumKeepsEarlierFailureAndCountsOnlyUnfinishedCandidatesAsCancelled() {
        BatchRaceResult<Integer> race = par.raceK(
                1,
                Arrays.asList(1, 2, 3),
                i -> {
                    if (i == 1) {
                        throw new IllegalStateException();
                    }
                    return null;
                },
                OPTIONS);
        ResultMetrics.race(registry, Operation.READ).record(race);
        assertThat(count("pis.scope.results", "kind", "race", "outcome", "success", "exit", "confirmed"))
                .isEqualTo(1);
        assertThat(count("pis.task.results", "role", "candidate", "reason", "none"))
                .isEqualTo(1);
        assertThat(count("pis.task.results", "outcome", "failed", "reason", "user_code_failure"))
                .isEqualTo(1);
        assertThat(count("pis.task.results", "outcome", "cancelled", "reason", "quorum_reached"))
                .isEqualTo(1);
        assertThat(count("pis.task.results")).isEqualTo(3);
    }

    @Test
    void repeatedAndConcurrentRecordingUsesOnlyBoundMeters() {
        ResultMetrics<TaskBatchResult<?>> recorder = ResultMetrics.batch(registry, Operation.READ);
        int bound = registry.getMeters().size();
        assertThat(bound).isLessThanOrEqualTo(28);
        TaskBatchResult<Integer> result = par.map(Arrays.asList(1, 2, 3), i -> i, OPTIONS);
        IntStream.range(0, 100).parallel().forEach(i -> recorder.record(result));
        for (int i = 0; i < 10; i++) {
            recorder.record(par.map(Collections.emptyList(), x -> x, BatchOptions.timeout("request-" + i, TIMEOUT)));
        }
        assertThat(registry.getMeters()).hasSize(bound);
        assertThat(count("pis.scope.results", "outcome", "success", "reason", "none"))
                .isEqualTo(110);
        assertThat(count("pis.task.results", "role", "element", "outcome", "success"))
                .isEqualTo(300);
        assertThat(count("pis.execution.exit.unconfirmed")).isZero();
    }

    @Test
    void userCancellationExceptionCountsAsFailureAndAwaitAllKeepsSiblings() {
        TaskBatchResult<Integer> batch = par.map(
                Arrays.asList(1, 2, 3),
                i -> {
                    if (i == 1) {
                        throw new CancellationException();
                    }
                    return i;
                },
                OPTIONS.joinPolicy(JoinPolicy.AWAIT_ALL));
        ResultMetrics.batch(registry, Operation.READ).record(batch);
        assertThat(count("pis.scope.results", "outcome", "failed", "reason", "user_code_failure"))
                .isEqualTo(1);
        assertThat(count("pis.task.results", "reason", "user_code_failure")).isEqualTo(1);
        assertThat(count("pis.task.results", "outcome", "success")).isEqualTo(2);
        assertThat(count("pis.task.results", "outcome", "cancelled")).isZero();
    }

    @Test
    void aSingleRejectedHandoffCanHaveMultipleLogicalFailures() {
        worker.shutdown();
        ResultMetrics.batch(registry, Operation.READ)
                .record(runtime.par(WORKER).map(Arrays.asList(1, 2, 3), i -> i, OPTIONS));
        assertThat(count("pis.scope.results", "reason", "submission_rejected")).isEqualTo(1);
        assertThat(count("pis.task.results", "reason", "submission_rejected")).isEqualTo(3);
    }

    @Test
    void failedReductionCountsOneCombinedScopeAndSeparateElementSuccesses() {
        ResultMetrics.combinedBatch(registry, Operation.READ)
                .record(par.mapAndCombine(Arrays.asList(1, 2), i -> i, OPTIONS, runtime.par(WORKER), values -> {
                    throw new IllegalArgumentException();
                }));
        assertThat(count("pis.scope.results")).isEqualTo(1);
        assertThat(count("pis.scope.results", "kind", "combined_batch", "outcome", "failed"))
                .isEqualTo(1);
        assertThat(count("pis.task.results", "role", "element", "outcome", "success"))
                .isEqualTo(2);
        assertThat(count("pis.task.results", "role", "combine", "reason", "user_code_failure"))
                .isEqualTo(1);
    }

    @Test
    void groupFailureCountsSkippedCombineWithoutCountingAggregateValue() {
        ResultMetrics.group(registry, Operation.READ)
                .record(runtime.group("group", TIMEOUT)
                        .par(TaskKey.named("bad"), par, () -> {
                            throw new IllegalArgumentException();
                        })
                        .combineValues(TaskKey.named("skip"), runtime.par(WORKER), values -> 1)
                        .runAll());
        assertThat(count("pis.task.results")).isEqualTo(2);
        assertThat(count("pis.task.results", "role", "member", "reason", "user_code_failure"))
                .isEqualTo(1);
        assertThat(count("pis.task.results", "role", "combine", "reason", "aborted_by_fail_fast"))
                .isEqualTo(1);
    }

    @Test
    void lateAdoptedSourcePreservesFrozenOutcomeAndUnconfirmedExit() {
        StubbornFuture source = new StubbornFuture();
        TaskGroupResult<Void> result;
        try {
            result = runtime.group("group", Duration.ofMillis(100))
                    .closeGrace(Duration.ZERO)
                    .adopt(TaskKey.named("late"), source)
                    .runAll();
        } finally {
            source.finish();
        }
        assertThat(result.members()).isEmpty();
        ResultMetrics.group(registry, Operation.READ).record(result);
        assertThat(count("pis.execution.exit.unconfirmed", "kind", "group")).isEqualTo(1);
        assertThat(count("pis.scope.results", "exit", "unconfirmed", "reason", "deadline_exceeded"))
                .isEqualTo(1);
        assertThat(count("pis.task.results", "role", "member", "outcome", "cancelled"))
                .isEqualTo(1);
        assertThat(count("pis.task.results", "role", "combine")).isZero();
    }

    private static final class StubbornFuture extends AbstractFuture<Integer> {
        @Override
        public boolean cancel(boolean interrupt) {
            return false;
        }

        void finish() {
            set(1);
        }
    }

    @Test
    void brokenCounterCannotReplaceOriginalFailure() {
        IllegalArgumentException original = new IllegalArgumentException();
        TaskBatchResult<Integer> result = par.map(
                Collections.singletonList(1),
                i -> {
                    throw original;
                },
                OPTIONS);
        SimpleMeterRegistry broken = new SimpleMeterRegistry() {
            @Override
            protected Counter newCounter(Meter.Id id) {
                return new Counter() {
                    @Override
                    public void increment(double amount) {
                        throw new IllegalStateException("broken");
                    }

                    @Override
                    public double count() {
                        return 0;
                    }

                    @Override
                    public Meter.Id getId() {
                        return id;
                    }
                };
            }
        };
        try {
            ResultMetrics.batch(broken, Operation.READ).record(result);
            assertThatThrownBy(result::valuesOrThrow).isSameAs(original);
        } finally {
            broken.close();
        }
    }
}
