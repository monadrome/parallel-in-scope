package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.junit.jupiter.api.Assertions.*;

import com.alibaba.ttl.threadpool.TtlExecutors;
import com.google.common.util.concurrent.MoreExecutors;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Properties of {@code design/task-group-api-and-options.md}. */
class GroupAndBatchOptionsPropertyTest {
    private static final ScopeLocal<Object> INPUT = ScopeLocal.named("input");

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    @SuppressWarnings("NullAway")
    void rejectedSettingsLeaveBindingsPolicyAndSignalOnTheCurrentStart(JoinPolicy policy) {
        try (GroupDraftFixture fixture = new GroupDraftFixture()) {
            for (boolean empty : new boolean[] {false, true}) {
                for (int signal = 0; signal < 4; signal++) {
                    GroupDraftFixture.Source request = new GroupDraftFixture.Source();
                    GroupDraftFixture.Source source = new GroupDraftFixture.Source();
                    GroupDraft.Start start = fixture.runtime.groupDraft("request", GroupDraftFixture.LIMIT);
                    assertSame(start, start.binding(INPUT, GroupDraftFixture.B));
                    assertSame(start, start.cancelOn(request));
                    assertSame(start, start.joinPolicy(policy));
                    assertSame(start, start.closeGrace(Duration.ZERO));
                    assertThrows(IllegalArgumentException.class, () -> start.closeGrace(Duration.ofNanos(-1)));
                    assertThrows(NullPointerException.class, () -> start.cancelOn(null));
                    assertThrows(NullPointerException.class, () -> start.joinPolicy(null));
                    assertThrows(NullPointerException.class, () -> start.binding(INPUT, null));
                    assertThrows(NullPointerException.class, () -> start.baseContext(null));
                    assertThrows(NullPointerException.class, () -> start.inheritOnly(INPUT, null));
                    assertThrows(NullPointerException.class, () -> start.inheritExcept((ScopeLocal<?>[]) null));
                    if (signal == 1) {
                        request.succeed(GroupDraftFixture.A);
                    } else if (signal == 2) {
                        request.fail(new IllegalStateException("request"));
                    } else if (signal == 3) {
                        assertTrue(request.cancel(false));
                    }
                    assertEquals(0, request.listeners);
                    if (empty) {
                        TaskGroupResult<Void> result = start.runAll().orThrow();
                        assertEquals(0, request.listeners);
                        assertTrue(result.terminationKindCounts().isEmpty());
                        assertTrue(result.unexitedExecutions().isEmpty());
                        assertTrue(result.executionExitConfirmed());
                        assertNull(result.terminalResult());
                        assertEquals(0, result.valuesOrThrow().size());
                    } else {
                        AtomicInteger entered = new AtomicInteger();
                        GroupDraft.Step step = start.adopt(GroupDraftFixture.A, source)
                                .par(GroupDraftFixture.B, fixture.par, () -> {
                                    entered.incrementAndGet();
                                    return INPUT.get();
                                });
                        GroupDraft.Combined<Object> complete =
                                step.combine(GroupDraftFixture.END, fixture.par, values -> entered.incrementAndGet());
                        assertEquals(0, request.listeners);
                        assertEquals(0, source.listeners);
                        if (signal == 0) {
                            source.fail(new IllegalArgumentException("business"));
                        }
                        TaskGroupResult<Object> result;
                        try (TaskGroup<Object> group = complete.submitAll()) {
                            // All handoffs are inline. Waiting here would hang on a lost request with the clock
                            // stopped.
                            String input = "policy=" + policy + " signal=" + signal;
                            assertTrue(group.convergenceFuture().isDone(), input);
                            assertTrue(source.isDone(), input);
                            result = group.finish();
                        } finally {
                            if (!source.isDone()) {
                                source.cancel(false);
                            }
                        }
                        assertEquals(1, request.listeners);
                        assertEquals(1, source.listeners);
                        if (signal != 0) {
                            assertEquals(0, entered.get());
                            assertEquals(List.of(true), source.cancellations);
                            assertEquals(
                                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                                    verifyNotNull(result.termination().cancellationReason())
                                            .kind());
                            for (TaskKey<Object> key :
                                    List.of(GroupDraftFixture.A, GroupDraftFixture.B, GroupDraftFixture.END)) {
                                assertEquals(
                                        CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                                        verifyNotNull(result.resultOf(key).cancellationReason())
                                                .kind());
                            }
                        } else {
                            assertEquals(policy == JoinPolicy.AWAIT_ALL ? 1 : 0, entered.get());
                            if (policy == JoinPolicy.AWAIT_ALL) {
                                assertSame(
                                        GroupDraftFixture.B,
                                        result.resultOf(GroupDraftFixture.B)
                                                .termination()
                                                .value());
                            }
                        }
                    }
                    assertEquals(0, fixture.clock.pendingHandles());
                }
            }
        }
    }

    @Test
    void failedDiagnosticDeliveryDoesNotPoisonLaterMessages() {
        for (int rejected = 0; rejected < 4; rejected++) {
            for (int broken = 0; broken < 4; broken++) {
                int refusal = rejected;
                AtomicInteger attempts = new AtomicInteger();
                List<Integer> handled = new ArrayList<>();
                List<Integer> expected = new ArrayList<>();
                try (var delivery = new Announcements(command -> {
                    if (attempts.getAndIncrement() == refusal) throw new RejectedExecutionException();
                    command.run();
                })) {
                    for (int i = 0; i < 5; i++) {
                        int message = i;
                        boolean fail = i == broken;
                        if (i != rejected && !fail) expected.add(i);
                        delivery.deliver(() -> {
                            if (fail) throw new IllegalStateException();
                            handled.add(message);
                        });
                    }
                }
                assertThat(attempts).hasValue(5);
                assertThat(handled)
                        .as("rejected=%s broken=%s", rejected, broken)
                        .isEqualTo(expected);
            }
        }
    }

    private static final ScopeLocal<String> KEY = ScopeLocal.named("key");

    @Test
    void independentEditsCommuteAndPreserveEarlierBatchOptions() {
        for (Duration timeout : new Duration[] {null, Duration.ofNanos(1), Duration.ofSeconds(Long.MAX_VALUE)}) {
            var base = timeout == null ? BatchOptions.inheritTimeout("b") : BatchOptions.timeout("b", timeout);
            for (int width : new int[] {1, 3, Integer.MAX_VALUE}) {
                for (Duration grace : List.of(Duration.ZERO, Duration.ofNanos(2))) {
                    for (JoinPolicy policy : JoinPolicy.values()) {
                        var sized = base.parallelism(width);
                        var configured = base.closeGrace(grace).joinPolicy(policy);
                        var forward = sized.closeGrace(grace).joinPolicy(policy).binding(KEY, "bound");
                        var reverse = base.binding(KEY, "bound")
                                .joinPolicy(policy)
                                .closeGrace(grace)
                                .parallelism(width);
                        check(base, timeout, Integer.MAX_VALUE, null, JoinPolicy.FAIL_FAST, null);
                        check(sized, timeout, width, null, JoinPolicy.FAIL_FAST, null);
                        check(configured, timeout, Integer.MAX_VALUE, grace, policy, null);
                        check(forward, timeout, width, grace, policy, "bound");
                        check(reverse, timeout, width, grace, policy, "bound");
                    }
                }
            }
        }
    }

    private static void check(
            BatchOptions options,
            @Nullable Duration timeout,
            int width,
            @Nullable Duration grace,
            JoinPolicy policy,
            @Nullable String binding) {
        assertThat(options.name()).isEqualTo("b");
        assertThat(options.timeout()).isEqualTo(Optional.ofNullable(timeout));
        assertThat(options.parallelism()).isEqualTo(width);
        assertThat(options.closeGrace()).isEqualTo(Optional.ofNullable(grace));
        assertThat(options.joinPolicy()).isEqualTo(policy);
        assertThat(options.resolveContext(ResolvedBindings.EMPTY, BindingLifetime.DEFAULT)
                        .find(KEY))
                .isEqualTo(binding);
    }

    @Test
    void contextEditsKeepTheSingleTaskBudgetAndWidth() {
        for (Duration timeout : new Duration[] {null, Duration.ofSeconds(9)}) {
            var base = timeout == null ? TaskOptions.inheritTimeout() : TaskOptions.timeout(timeout);
            var isolated = base.baseContext(ScopeContext.empty().with(KEY, "base"));
            var inherited = isolated.inheritNone();
            var bound = inherited.binding(KEY, "bound");
            for (TaskOptions version : List.of(base, isolated, inherited, bound)) {
                assertThat(version.timeout()).isEqualTo(Optional.ofNullable(timeout));
                UnitSpec spec = version.spec("member");
                assertThat(spec.name()).isEqualTo("member");
                assertThat(spec.requestedParallelism()).isEqualTo(1);
                assertThat(spec.timeout()).isEqualTo(timeout);
            }
            for (boolean supplied : List.of(false, true)) {
                ResolvedBindings parent = supplied
                        ? ResolvedBindings.of(ScopeContext.empty().with(KEY, "parent"))
                        : ResolvedBindings.EMPTY;
                assertThat(base.resolveContext(parent, BindingLifetime.DEFAULT).find(KEY))
                        .isEqualTo(supplied ? "parent" : null);
                assertThat(isolated.resolveContext(parent, BindingLifetime.DEFAULT)
                                .find(KEY))
                        .isEqualTo("base");
                assertThat(inherited
                                .resolveContext(parent, BindingLifetime.DEFAULT)
                                .find(KEY))
                        .isNull();
                assertThat(bound.resolveContext(parent, BindingLifetime.DEFAULT).find(KEY))
                        .isEqualTo("bound");
            }
        }
    }

    @Test
    @SuppressWarnings("NullAway") // Include the public null guards in the boundary table.
    void timeoutAndCleanupDifferOnlyAtZero() {
        BatchOptions base = BatchOptions.inheritTimeout("b");
        for (long seconds : new long[] {Long.MIN_VALUE, -1, 0, 1, Long.MAX_VALUE}) {
            for (int nanos : new int[] {0, 1, 999999999}) {
                Duration d = Duration.ofSeconds(seconds, nanos);
                if (seconds < 0) assertThatIllegalArgumentException().isThrownBy(() -> base.closeGrace(d));
                else assertThat(base.closeGrace(d).closeGrace()).contains(d);
                if (seconds < 0 || (seconds == 0 && nanos == 0)) {
                    assertThatIllegalArgumentException().isThrownBy(() -> BatchOptions.timeout("b", d));
                    assertThatIllegalArgumentException().isThrownBy(() -> TaskOptions.timeout(d));
                } else {
                    assertThat(BatchOptions.timeout("b", d).timeout()).contains(d);
                    assertThat(TaskOptions.timeout(d).timeout()).contains(d);
                }
            }
        }
        assertThatNullPointerException().isThrownBy(() -> base.closeGrace(null));
        assertThatNullPointerException().isThrownBy(() -> BatchOptions.timeout("b", null));
        assertThatNullPointerException().isThrownBy(() -> TaskOptions.timeout(null));
    }

    @Test
    void snapshotWidthUsesTheOriginalRequestAfterShrinkingAndGrowing() {
        var direct = MoreExecutors.newDirectExecutorService();
        var id = ParId.of("worker");
        try {
            for (boolean timed : List.of(false, true)) {
                var builder = ParRuntime.builder().register(id, direct);
                if (timed) builder.recordTimings();
                try (var runtime = builder.build()) {
                    for (int width : new int[] {1, 2, 7, Integer.MAX_VALUE}) {
                        var spec = BatchOptions.timeout("w", Duration.ofSeconds(1))
                                .parallelism(width)
                                .spec();
                        var original = MultiTaskContext.resolve(
                                MultiTaskContext.resolution(spec, 3).executor(runtime.par(id)));
                        for (int size : new int[] {0, 1, width - 1, width, Integer.MAX_VALUE}) {
                            var snapshot = original.forSnapshot(0).forSnapshot(size);
                            assertThat(snapshot.taskCount()).isEqualTo(size);
                            assertThat(snapshot.effectiveParallelism())
                                    .as("width=%s, size=%s", width, size)
                                    .isEqualTo(Math.min(width, size));
                            assertThat(snapshot.unitId()).isSameAs(original.unitId());
                            assertThat(snapshot.name()).isEqualTo("w");
                            assertThat(snapshot.cancellationToken()).isSameAs(original.cancellationToken());
                            assertThat(snapshot.deadlineNanos()).isEqualTo(original.deadlineNanos());
                            assertThat(snapshot.executor()).isSameAs(original.executor());
                            assertThat(snapshot.timingsEnabled()).isEqualTo(timed);
                            assertThat(original.taskCount()).isEqualTo(3);
                        }
                    }
                }
            }
        } finally {
            direct.shutdownNow();
        }
    }

    @Timeout(20)
    @Test
    @SuppressWarnings("ReferenceEquality") // Distinguish the supplied wrapper from its delegate.
    void policyInspectionUnwrapsTtlWhileSubmissionAndOwnershipUseTheSuppliedExecutor() {
        try (RuntimeAdmissionFixture fixture = new RuntimeAdmissionFixture()) {
            for (var policy : List.of(
                    new ThreadPoolExecutor.AbortPolicy(),
                    new ThreadPoolExecutor.CallerRunsPolicy(),
                    new ThreadPoolExecutor.DiscardPolicy(),
                    new ThreadPoolExecutor.DiscardOldestPolicy())) {
                var pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1), policy);
                try {
                    for (ExecutorService supplied :
                            List.of(pool, TtlExecutors.getTtlExecutorService(pool), fixture.direct)) {
                        var executor = new ExecutorRuntime(supplied);
                        assertThat(executor.submissionExecutor()).isSameAs(supplied);
                        assertThat(executor.identity().suppliedExecutor()).isSameAs(supplied);
                        assertThat(executor.introspectableExecutor())
                                .isSameAs(supplied == fixture.direct ? fixture.direct : pool);
                        assertThat(executor.threadPoolBacked()).isEqualTo(supplied != fixture.direct);
                        var builder = ParRuntime.builder()
                                .register(RuntimeAdmissionFixture.FIRST, supplied)
                                .announcements(ignored -> {});
                        if (supplied != fixture.direct
                                && (policy instanceof ThreadPoolExecutor.DiscardPolicy
                                        || policy instanceof ThreadPoolExecutor.DiscardOldestPolicy)) {
                            assertThatIllegalArgumentException().isThrownBy(builder::build);
                        } else {
                            try (var runtime = builder.build()) {
                                assertThat(runtime.par(RuntimeAdmissionFixture.FIRST)
                                                .executorRuntime()
                                                .submissionExecutor())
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
    }
}
