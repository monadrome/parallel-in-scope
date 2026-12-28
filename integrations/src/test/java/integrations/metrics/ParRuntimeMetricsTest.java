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
import io.github.monadrome.parallelinscope.ParRuntimeStats;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.micrometer.ParRuntimeMetrics;
import io.github.monadrome.parallelinscope.micrometer.ScopeLifecycleMetricsBinder;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.FunctionTimer;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(15)
class ParRuntimeMetricsTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final BatchOptions OPTIONS =
            BatchOptions.timeout("dynamic-name", TIMEOUT).parallelism(1);
    private static final ParId INLINE = ParId.of("inline");
    private static final ParId WORKER = ParId.of("worker");
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ExecutorService inline = MoreExecutors.newDirectExecutorService();
    private final ExecutorService worker = Executors.newFixedThreadPool(3);
    private final ParRuntime runtime = ParRuntime.builder()
            .register(INLINE, inline)
            .register(WORKER, worker)
            .recordStats("read")
            .build();
    private final Par par = runtime.par(INLINE);

    @BeforeEach
    void bind() {
        new ParRuntimeMetrics(runtime).withReasons().bindTo(registry);
    }

    @AfterEach
    void close() {
        runtime.close();
        worker.shutdownNow();
        inline.shutdownNow();
        registry.close();
    }

    private double count(String name, String... tags) {
        return registry.get(name).tag("runtime", "default").tags(tags).functionCounters().stream()
                .mapToDouble(FunctionCounter::count)
                .sum();
    }

    @Test
    void compactBinderAggregatesCausesWithoutDoublingAnyOutcome() {
        par.batch(OPTIONS)
                .map(Arrays.asList(1, 2, 3), i -> {
                    if (i == 1) {
                        throw new IllegalArgumentException();
                    }
                    return i;
                })
                .raceK(1);
        worker.shutdown();
        runtime.par(WORKER)
                .batch(OPTIONS)
                .map(Collections.singletonList(1), i -> i)
                .runAll();
        SimpleMeterRegistry compact = new SimpleMeterRegistry();
        try {
            new ParRuntimeMetrics(runtime).bindTo(compact);
            assertThat(compact.getMeters()).hasSize(3 + 2 * 70);
            assertThat(registry.getMeters()).hasSize(3 + 2 * 154);
            assertThat(compact.find("pis.scope.duration").functionTimers()).isEmpty();
            for (String outcome : Arrays.asList("failed", "cancelled", "success")) {
                String reason = outcome.equals("success") ? "none" : "all";
                for (String metric : Arrays.asList("pis.task.results", "pis.scope.results")) {
                    assertThat(
                                    compact
                                            .get(metric)
                                            .tags("outcome", outcome, "reason", reason)
                                            .functionCounters()
                                            .stream()
                                            .mapToDouble(FunctionCounter::count)
                                            .sum())
                            .isEqualTo(count(metric, "outcome", outcome));
                }
            }
            assertThat(compact.find("pis.task.results")
                            .tag("reason", "user_code_failure")
                            .functionCounters())
                    .isEmpty();
            assertThat(runtime.stats().failedTasks()).isEqualTo(2);
            assertThat(runtime.stats().cancelledTasks()).isOne();
        } finally {
            compact.close();
        }
    }

    @Test
    void timingMetersReadExistingTotalsAndContinueTrackingNewScopes() {
        SimpleMeterRegistry target = new SimpleMeterRegistry();
        try (ParRuntime timed = ParRuntime.builder()
                .register(INLINE, inline)
                .register(WORKER, worker)
                .recordTimings()
                .build()) {
            Par input = timed.par(INLINE);
            input.batch(OPTIONS)
                    .map(Arrays.asList(1, 2), i -> i)
                    .combine(timed.par(WORKER), List::size)
                    .runAll();
            new ParRuntimeMetrics(timed).bindTo(target);
            assertThat(target.getMeters()).hasSize(123);
            ParRuntimeStats.Timings times = timed.stats()
                    .scope("other", ParRuntimeStats.Kind.COMBINED_BATCH)
                    .timings();
            String[] scope = {"kind", "combined_batch", "operation", "other", "runtime", "default"};
            verifyTimer(target.get("pis.scope.duration").tags(scope).functionTimer(), times.scopeDuration());
            verifyTimer(target.get("pis.scope.cleanup.duration").tags(scope).functionTimer(), times.cleanupDuration());
            verifyTimer(
                    target.get("pis.task.execution.duration")
                            .tags(scope)
                            .tag("role", "element")
                            .functionTimer(),
                    times.tasks().executionDuration());
            verifyTimer(
                    target.get("pis.task.wait.duration")
                            .tags(scope)
                            .tag("role", "combine")
                            .functionTimer(),
                    times.combine().waitDuration());
            verifyTimer(
                    target.get("pis.task.pre.submission.duration")
                            .tags(scope)
                            .tag("role", "combine")
                            .functionTimer(),
                    times.combine().preSubmissionDuration());
            verifyTimer(
                    target.get("pis.task.dispatch.duration")
                            .tags(scope)
                            .tag("role", "element")
                            .functionTimer(),
                    times.tasks().dispatchDuration());
            assertThat(target.get("pis.scope.size")
                            .tags(scope)
                            .tag("range", "2-4")
                            .functionCounter()
                            .count())
                    .isOne();
            timed.group("failed", TIMEOUT)
                    .par(TaskKey.named("bad"), input, () -> {
                        throw new IllegalStateException();
                    })
                    .combineValues(TaskKey.named("skipped"), timed.par(WORKER), values -> 1)
                    .runAll();
            assertThat(target.get("pis.task.never.started")
                            .tags("kind", "group", "role", "combine")
                            .functionCounter()
                            .count())
                    .isOne();
            assertThat(target.get("pis.task.observation.missing")
                            .tags("kind", "group", "role", "combine")
                            .functionCounter()
                            .count())
                    .isZero();
            assertThat(target.get("pis.task.untimed")
                            .tags("kind", "group", "role", "combine")
                            .functionCounter()
                            .count())
                    .isOne();
            assertThat(target.get("pis.task.execution.duration")
                            .tags("kind", "group", "role", "combine")
                            .functionTimer()
                            .count())
                    .isZero();
            assertThat(target.get("pis.task.execution.duration")
                            .tags("kind", "group", "role", "member")
                            .functionTimer()
                            .count())
                    .isOne();
        } finally {
            target.close();
        }
    }

    private static void verifyTimer(FunctionTimer meter, ParRuntimeStats.Timer timer) {
        assertThat(meter.count()).isEqualTo((double) timer.count());
        assertThat(meter.totalTime(TimeUnit.NANOSECONDS))
                .isCloseTo(timer.totalNanos(), org.assertj.core.data.Offset.offset(0.01));
    }

    @Test
    void successfulRaceCountsBothUnconfirmedLosersUnderOneName() throws InterruptedException {
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        try {
            BatchRaceResult<Integer> race = runtime.par(WORKER)
                    .batch("read", TIMEOUT)
                    .closeGrace(Duration.ZERO)
                    .map(Arrays.asList(1, 2, 3), i -> {
                        if (i == 3) {
                            assertThat(Uninterruptibles.awaitUninterruptibly(entered, 3, TimeUnit.SECONDS))
                                    .isTrue();
                        } else {
                            entered.countDown();
                            assertThat(Uninterruptibles.awaitUninterruptibly(release, 10, TimeUnit.SECONDS))
                                    .isTrue();
                        }
                        return i;
                    })
                    .raceK(1);
            assertThat(registry.get("pis.runtime.runs.exit.unconfirmed")
                            .tag("runtime", "default")
                            .gauge()
                            .value())
                    .isEqualTo(1);
            assertThat(registry.get("pis.runtime.admissions.active").gauge().value())
                    .isZero();
            assertThat(race.unexitedExecutions().values()).containsExactly(2);
            assertThat(race.termination().successful()).isTrue();
            assertThat(count("pis.execution.exit.unconfirmed", "kind", "race")).isEqualTo(2);
            assertThat(count("pis.scope.results", "outcome", "success", "exit", "unconfirmed"))
                    .isEqualTo(1);
            assertThat(count("pis.task.results", "reason", "quorum_reached")).isEqualTo(2);
        } finally {
            release.countDown();
        }
        // The completion listener can still be draining when the race returns.
        runtime.close();
        assertThat(runtime.awaitQuiescence(TIMEOUT)).isTrue();
        assertThat(registry.get("pis.runtime.runs.undrained").gauge().value()).isZero();
        assertThat(registry.get("pis.runtime.runs.exit.unconfirmed").gauge().value())
                .isZero();
        assertThat(count("pis.execution.exit.unconfirmed", "kind", "race")).isEqualTo(2);
    }

    @Test
    void quorumKeepsEarlierFailureAndCountsOnlyUnfinishedCandidatesAsCancelled() {
        BatchRaceResult<Integer> race = par.batch(OPTIONS)
                .<Integer, Integer>map(Arrays.asList(1, 2, 3), i -> {
                    if (i == 1) {
                        throw new IllegalStateException();
                    }
                    return null;
                })
                .raceK(1);
        assertThat(race.termination().successful()).isTrue();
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
    void concurrentCallsUseOnlyBoundMeters() {
        int bound = registry.getMeters().size();
        IntStream.range(0, 100)
                .parallel()
                .forEach(i -> par.batch("read", TIMEOUT)
                        .map(Arrays.asList(1, 2, 3), x -> x)
                        .runAll());
        for (int i = 0; i < 10; i++) {
            par.batch("request-" + i, TIMEOUT)
                    .map(Collections.emptyList(), x -> x)
                    .runAll();
        }
        assertThat(count("pis.scope.results", "operation", "read")).isEqualTo(100);
        assertThat(count("pis.scope.results", "operation", "other")).isEqualTo(10);
        assertThat(registry.getMeters()).hasSize(bound);
        assertThat(count("pis.scope.results", "outcome", "success", "reason", "none"))
                .isEqualTo(110);
        assertThat(count("pis.task.results", "role", "element", "outcome", "success"))
                .isEqualTo(300);
        assertThat(count("pis.execution.exit.unconfirmed")).isZero();
    }

    @Test
    void userCancellationExceptionCountsAsFailureAndAwaitAllKeepsSiblings() {
        TaskBatchResult<Integer> batch = par.batch(OPTIONS.joinPolicy(JoinPolicy.AWAIT_ALL))
                .map(Arrays.asList(1, 2, 3), i -> {
                    if (i == 1) {
                        throw new CancellationException();
                    }
                    return i;
                })
                .runAll();
        assertThat(batch.termination().successful()).isFalse();
        assertThat(count("pis.scope.results", "outcome", "failed", "reason", "user_code_failure"))
                .isEqualTo(1);
        assertThat(count("pis.task.results", "reason", "user_code_failure")).isEqualTo(1);
        assertThat(count("pis.task.results", "outcome", "success")).isEqualTo(2);
        assertThat(count("pis.task.results", "outcome", "cancelled")).isZero();
    }

    @Test
    void aSingleRejectedHandoffCanHaveMultipleLogicalFailures() {
        worker.shutdown();
        runtime.par(WORKER).batch(OPTIONS).map(Arrays.asList(1, 2, 3), i -> i).runAll();
        assertThat(count("pis.scope.results", "reason", "submission_rejected")).isEqualTo(1);
        assertThat(count("pis.task.results", "reason", "submission_rejected")).isEqualTo(3);
    }

    @Test
    void failedReductionCountsOneCombinedScopeAndSeparateElementSuccesses() {
        par.batch(OPTIONS)
                .map(Arrays.asList(1, 2), i -> i)
                .combine(runtime.par(WORKER), values -> {
                    throw new IllegalArgumentException();
                })
                .runAll();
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
        runtime.group("group", TIMEOUT)
                .par(TaskKey.named("bad"), par, () -> {
                    throw new IllegalArgumentException();
                })
                .combineValues(TaskKey.named("skip"), runtime.par(WORKER), values -> 1)
                .runAll();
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
    void closedRegistryCannotReplaceOriginalFailure() {
        registry.close();
        IllegalArgumentException original = new IllegalArgumentException();
        TaskBatchResult<Integer> result = par.batch(OPTIONS)
                .<Integer, Integer>map(Collections.singletonList(1), i -> {
                    throw original;
                })
                .runAll();
        assertThatThrownBy(result::valuesOrThrow).isSameAs(original);
        assertThat(runtime.stats().failedScopes()).isEqualTo(1);
    }

    @Test
    void bindingRequiresStatisticsAndUniqueNamesWithinARegistry() {
        SimpleMeterRegistry other = new SimpleMeterRegistry();
        try (ParRuntime disabled = ParRuntime.builder().build()) {
            assertThatThrownBy(() -> new ParRuntimeMetrics(disabled).bindTo(other))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(other.getMeters()).isEmpty();
            assertThatThrownBy(() -> new ParRuntimeMetrics(runtime, " ")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ParRuntimeMetrics(runtime, "default").bindTo(registry))
                    .isInstanceOf(IllegalStateException.class);
            par.batch(OPTIONS).map(Collections.singletonList(1), i -> i).runAll();
            new ParRuntimeMetrics(runtime).bindTo(other);
            assertThat(other.get("pis.scope.results").functionCounters().stream()
                            .mapToDouble(FunctionCounter::count)
                            .sum())
                    .isEqualTo(1);
        } finally {
            other.close();
        }
    }

    @Test
    void deniedMetersStillReserveTheRuntimeIdentity() {
        SimpleMeterRegistry filtered = new SimpleMeterRegistry();
        try (ParRuntime second = ParRuntime.builder().recordStats().build()) {
            filtered.config().meterFilter(MeterFilter.deny());
            new ParRuntimeMetrics(runtime).bindTo(filtered);
            assertThat(filtered.getMeters()).isEmpty();
            assertThatThrownBy(() -> new ParRuntimeMetrics(second).bindTo(filtered))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("already bound");
        } finally {
            filtered.close();
        }
    }

    @Test
    void renamedMetersStillReserveTheRuntimeIdentity() {
        SimpleMeterRegistry renamed = new SimpleMeterRegistry();
        try (ParRuntime second = ParRuntime.builder().recordStats().build()) {
            renamed.config().meterFilter(new MeterFilter() {
                @Override
                public Meter.Id map(Meter.Id id) {
                    return id.withName("app." + id.getName());
                }
            });
            new ParRuntimeMetrics(runtime, "worker").bindTo(renamed);
            assertThatThrownBy(() -> new ParRuntimeMetrics(second, "worker").bindTo(renamed))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("already bound");
        } finally {
            renamed.close();
        }
    }

    @Test
    void compositeAndChildCannotUseTheSameIdentityInEitherOrder() {
        for (boolean compositeFirst : new boolean[] {true, false}) {
            CompositeMeterRegistry parent = new CompositeMeterRegistry();
            SimpleMeterRegistry child = new SimpleMeterRegistry();
            try (ParRuntime second = ParRuntime.builder().recordStats().build()) {
                parent.add(child);
                new ParRuntimeMetrics(runtime).bindTo(compositeFirst ? parent : child);
                assertThatThrownBy(() -> new ParRuntimeMetrics(second).bindTo(compositeFirst ? child : parent))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("already bound");
                new ParRuntimeMetrics(second, "background").bindTo(parent);
                assertThat(child.get("pis.runtime.admissions.active").gauges()).hasSize(2);
            } finally {
                parent.close();
                child.close();
            }
        }
    }

    @Test
    void existingSeriesOnALateChildPreventDirectRebinding() {
        CompositeMeterRegistry parent = new CompositeMeterRegistry();
        SimpleMeterRegistry child = new SimpleMeterRegistry();
        try (ParRuntime second = ParRuntime.builder().recordStats().build()) {
            new ParRuntimeMetrics(runtime).bindTo(parent);
            parent.add(child);
            assertThatThrownBy(() -> new ParRuntimeMetrics(second).bindTo(child))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("already bound");
        } finally {
            parent.close();
            child.close();
        }
    }

    @Test
    void duplicatePreflightLeavesUnusedChildrenAvailable() {
        CompositeMeterRegistry parent = new CompositeMeterRegistry();
        SimpleMeterRegistry one = new SimpleMeterRegistry();
        SimpleMeterRegistry two = new SimpleMeterRegistry();
        try (ParRuntime second = ParRuntime.builder().recordStats().build()) {
            parent.add(one).add(two);
            Iterator<MeterRegistry> children = parent.getRegistries().iterator();
            MeterRegistry available = children.next();
            MeterRegistry occupied = children.next();
            new ParRuntimeMetrics(runtime).bindTo(occupied);
            assertThatThrownBy(() -> new ParRuntimeMetrics(second).bindTo(parent))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(available.getMeters()).isEmpty();
            new ParRuntimeMetrics(second).bindTo(available);
            assertThatThrownBy(() -> new ParRuntimeMetrics(second).bindTo(occupied))
                    .isInstanceOf(IllegalStateException.class);
        } finally {
            parent.close();
            one.close();
            two.close();
        }
    }

    @Test
    void rejectedCompositeCannotExcludeAnOverlappingValidBind() throws Exception {
        CountDownLatch inspecting = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        class PausingRegistry extends SimpleMeterRegistry {
            final AtomicBoolean pause = new AtomicBoolean();

            @Override
            public List<Meter> getMeters() {
                if (pause.compareAndSet(true, false)) {
                    inspecting.countDown();
                    assertThat(Uninterruptibles.awaitUninterruptibly(proceed, 5, TimeUnit.SECONDS))
                            .isTrue();
                }
                return super.getMeters();
            }
        }
        CompositeMeterRegistry parent = new CompositeMeterRegistry();
        PausingRegistry one = new PausingRegistry();
        PausingRegistry two = new PausingRegistry();
        try (ParRuntime second = ParRuntime.builder().recordStats().build()) {
            parent.add(one).add(two);
            Iterator<MeterRegistry> children = parent.getRegistries().iterator();
            PausingRegistry available = (PausingRegistry) children.next();
            new ParRuntimeMetrics(runtime).bindTo(children.next());
            available.pause.set(true);
            Future<?> rejected =
                    worker.submit(() -> assertThatThrownBy(() -> new ParRuntimeMetrics(runtime).bindTo(parent))
                            .isInstanceOf(IllegalStateException.class));
            try {
                assertThat(inspecting.await(3, TimeUnit.SECONDS)).isTrue();
                new ParRuntimeMetrics(second).bindTo(available);
            } finally {
                proceed.countDown();
            }
            rejected.get(3, TimeUnit.SECONDS);
            assertThat(available.getMeters()).isNotEmpty();
        } finally {
            parent.close();
            one.close();
            two.close();
        }
    }

    @Test
    void concurrentDuplicateBindingAllowsOneWinner() {
        SimpleMeterRegistry other = new SimpleMeterRegistry();
        try {
            long bound = IntStream.range(0, 8)
                    .parallel()
                    .filter(i -> {
                        try {
                            new ParRuntimeMetrics(runtime).withReasons().bindTo(other);
                            return true;
                        } catch (IllegalStateException duplicate) {
                            assertThat(duplicate).hasMessageContaining("already bound");
                            return false;
                        }
                    })
                    .count();
            assertThat(bound).isEqualTo(1);
            assertThat(other.getMeters()).hasSameSizeAs(registry.getMeters());
        } finally {
            other.close();
        }
    }

    private static final String PREFIX = "pis.scope.lifecycle.";

    @Test
    void lifecycleOnlyIncludesHistoryAndExceptionalExits() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try (ParRuntime runtime = ParRuntime.builder()
                .recordStats("named")
                .recordScopeLifecycleMetrics()
                .build()) {
            assertThat(runtime.group("named", Duration.ofSeconds(2)).runAll().members())
                    .isEmpty();
            new ScopeLifecycleMetricsBinder(runtime, "local").bindTo(registry);
            assertThat(registry.getMeters()).hasSize(88).allSatisfy(meter -> {
                assertThat(meter.getId().getName()).startsWith(PREFIX);
                assertThat(meter.getId().getTag("runtime")).isEqualTo("local");
                assertThat(meter.getId().getTag("operation")).isNull();
            });
            String[] tags = {"kind", "group", "runtime", "local"};
            assertThat(registry.get(PREFIX + "delivered")
                            .tags(tags)
                            .functionCounter()
                            .count())
                    .isEqualTo(1);
            assertThat(registry.get(PREFIX + "cleanup.waits")
                            .tags(tags)
                            .tags("path", "normal", "outcome", "confirmed")
                            .functionCounter()
                            .count())
                    .isEqualTo(1);
            runtime.close();
            assertThatThrownBy(
                            () -> runtime.group("other", Duration.ofSeconds(2)).runAll())
                    .isInstanceOf(IllegalStateException.class);
            assertThat(registry.get(PREFIX + "started")
                            .tags(tags)
                            .functionCounter()
                            .count())
                    .isEqualTo(2);
            assertThat(registry.get(PREFIX + "undelivered")
                            .tags(tags)
                            .tag("stage", "admission")
                            .functionCounter()
                            .count())
                    .isEqualTo(1);
            FunctionTimer timer = registry.get(PREFIX + "undelivered.duration")
                    .tags(tags)
                    .tag("stage", "admission")
                    .functionTimer();
            assertThat(timer.count()).isEqualTo(1);
            assertThat(timer.totalTime(TimeUnit.NANOSECONDS)).isPositive();
        } finally {
            registry.close();
        }
    }

    @Test
    void eitherOrderPermitsBothFamiliesExactlyOnceOnlyForTheSameOwner() {
        for (boolean lifecycleFirst : new boolean[] {true, false}) {
            SimpleMeterRegistry child = new SimpleMeterRegistry();
            CompositeMeterRegistry registry = new CompositeMeterRegistry();
            try (ParRuntime runtime =
                            ParRuntime.builder().recordScopeLifecycleMetrics().build();
                    ParRuntime other =
                            ParRuntime.builder().recordScopeLifecycleMetrics().build()) {
                registry.add(child);
                ParRuntimeMetrics results = new ParRuntimeMetrics(runtime);
                ScopeLifecycleMetricsBinder lifecycle = new ScopeLifecycleMetricsBinder(runtime);
                if (lifecycleFirst) {
                    lifecycle.bindTo(registry);
                    assertThatThrownBy(() -> new ParRuntimeMetrics(other).bindTo(child))
                            .isInstanceOf(IllegalStateException.class);
                    results.bindTo(registry);
                } else {
                    results.bindTo(registry);
                    assertThat(registry.find(PREFIX + "started").meters()).isEmpty();
                    assertThatThrownBy(() -> new ScopeLifecycleMetricsBinder(other).bindTo(child))
                            .isInstanceOf(IllegalStateException.class);
                    lifecycle.bindTo(registry);
                }
                assertThat(child.find(PREFIX + "started").meters()).hasSize(4);
                assertThat(child.find("pis.scope.results").meters()).isNotEmpty();
                assertThatThrownBy(() -> lifecycle.bindTo(child)).isInstanceOf(IllegalStateException.class);
                assertThatThrownBy(() -> results.bindTo(registry)).isInstanceOf(IllegalStateException.class);
            } finally {
                registry.close();
                child.close();
            }
        }
    }

    @Test
    void disabledCollectionDoesNotClaimANameButFilteredMetersDo() {
        SimpleMeterRegistry target = new SimpleMeterRegistry();
        try (ParRuntime disabled = ParRuntime.builder().recordTimings().build();
                ParRuntime enabled =
                        ParRuntime.builder().recordScopeLifecycleMetrics().build()) {
            target.config().meterFilter(MeterFilter.deny());
            assertThatThrownBy(() -> new ScopeLifecycleMetricsBinder(disabled).bindTo(target))
                    .isInstanceOf(IllegalStateException.class);
            ScopeLifecycleMetricsBinder binder = new ScopeLifecycleMetricsBinder(enabled);
            binder.bindTo(target);
            assertThat(target.getMeters()).isEmpty();
            assertThatThrownBy(() -> binder.bindTo(target)).isInstanceOf(IllegalStateException.class);
            new ParRuntimeMetrics(enabled).bindTo(target);
            assertThatThrownBy(() -> new ScopeLifecycleMetricsBinder(enabled, " "))
                    .isInstanceOf(IllegalArgumentException.class);
        } finally {
            target.close();
        }
    }
}
