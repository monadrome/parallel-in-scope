package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.AdoptedFutureFixture.Source;
import io.github.monadrome.parallelinscope.DeadlineCases.Clock;
import io.github.monadrome.parallelinscope.ParRuntimeStats.Kind;
import io.github.monadrome.parallelinscope.ScopeLifecycleMetrics.Path;
import io.github.monadrome.parallelinscope.ScopeLifecycleMetrics.WaitOutcome;
import java.io.IOException;
import java.math.BigInteger;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Properties of {@code design/synchronous-scope-exit.md}. */
class SynchronousScopeExitResultPropertyTest {
    @ParameterizedTest
    @ValueSource(strings = {"acknowledgement", "lean", "wrapped", "business", "interrupt"})
    @org.junit.jupiter.api.DisplayName(
            "Only cancellation evidence determines the log level, regardless of suppressed exceptions")
    void suppressedFailuresOverrideAbortAndInterruptProvenance(String shape) {
        Logger logger = Logger.getLogger(ExecutionPhaseHintFuture.class.getName());
        Level previous = logger.getLevel();
        boolean inherited = logger.getUseParentHandlers();
        List<LogRecord> records = new ArrayList<>();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord event) {
                records.add(event);
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        logger.addHandler(capture);
        try {
            logger.setUseParentHandlers(false);
            logger.setLevel(Level.ALL);
            for (boolean abort : List.of(true, false)) {
                for (boolean suppressed : List.of(true, false)) {
                    for (String delivery : List.of("none", "cleared", "retained")) {
                        String input = "abort=" + abort + " suppressed=" + suppressed + " delivery=" + delivery;
                        records.clear();
                        TaskExecutionContext task = PreparedStates.singleTaskContext("late");
                        AtomicInteger aborted = new AtomicInteger();
                        AtomicReference<ExecutionPhaseHintFuture<Object>> self = new AtomicReference<>();
                        AtomicReference<Exception> thrown = new AtomicReference<>();
                        ExecutionPhaseHintFuture<Object> command = TaskSubmissions.prepare(task, () -> {
                            if (abort) Checkpoints.onCancellation(aborted::incrementAndGet);
                            task.multiTaskContext().cancellationToken().cancel();
                            verifyNotNull(self.get()).cancel(!delivery.equals("none"));
                            if (delivery.equals("cleared")) Thread.interrupted();
                            Exception failure;
                            if (shape.equals("acknowledgement"))
                                failure = assertThrows(CheckpointCancellation.class, Checkpoints::checkpoint);
                            else if (shape.equals("lean")) failure = new LeanCancellationException("user");
                            else if (shape.equals("wrapped"))
                                failure = new Exception(
                                        assertThrows(CheckpointCancellation.class, Checkpoints::checkpoint));
                            else if (shape.equals("interrupt")) failure = new InterruptedException();
                            else failure = new Exception();
                            if (suppressed) failure.addSuppressed(new Exception("close"));
                            thrown.set(failure);
                            throw failure;
                        });
                        self.set(command);
                        Task<Object> view =
                                Task.of("late", task.multiTaskContext().cancellationToken(), command);
                        command.run();
                        boolean acknowledged = abort
                                || shape.equals("acknowledgement")
                                || (shape.equals("interrupt") && delivery.equals("cleared"));
                        assertTrue(command.isCancelled(), input);
                        assertEquals(
                                TaskTermination.Kind.CANCELLED,
                                ImmediateResult.fromTask(view).termination().kind(),
                                input);
                        assertEquals(abort ? 1 : 0, aborted.get(), input);
                        assertEquals(1, records.size(), input);
                        org.junit.jupiter.api.Assertions.assertNull(
                                records.get(0).getThrown(), input);
                        Exception original = verifyNotNull(thrown.get());
                        assertTrue(
                                records.get(0)
                                        .getMessage()
                                        .endsWith(" with " + original.getClass().getName()),
                                input);
                        assertEquals(suppressed ? 1 : 0, original.getSuppressed().length, input);
                        assertEquals(
                                acknowledged ? Level.FINE : Level.WARNING,
                                records.get(0).getLevel(),
                                input);
                    }
                }
            }
        } finally {
            logger.removeHandler(capture);
            logger.setLevel(previous);
            logger.setUseParentHandlers(inherited);
        }
    }

    @Test
    void changingTheObservationMaskNeverChangesCountsOrThePayloads() {
        List<Integer> payload = new ArrayList<>();
        List<ImmediateResult<List<Integer>>> original = ImmutableList.of(
                ImmediateResult.succeeded(payload),
                ImmediateResult.cancelled(CancellationReason.deadlineExceeded(), new CancellationException()),
                ImmediateResult.failed(FailureCause.submissionRejected(new IllegalStateException())));
        for (int mask = 0; mask < 1 << original.size(); mask++) {
            String input = "mask=" + mask;
            List<ImmediateResult<List<Integer>>> items = new ArrayList<>(original);
            List<TaskExitObservation<List<Integer>>> observations = new ArrayList<>();
            for (int i = 0; i < items.size(); i++) {
                ImmediateResult<List<Integer>> item = items.get(i);
                observations.add(
                        (mask & (1 << i)) == 0
                                ? null
                                : TaskExitObservation.snapshot(
                                        "batch",
                                        null,
                                        i,
                                        1,
                                        2,
                                        3,
                                        item.termination(),
                                        item.termination().value(),
                                        item.throwable()));
            }
            List<TaskExitObservation<List<Integer>>> snapshot = new ArrayList<>(observations);
            Map<String, Integer> outstanding = new HashMap<>();
            if ((mask & 2) == 0) {
                outstanding.put("batch", 1);
            }
            TaskBatchResult<List<Integer>> frozen = new TaskBatchResult<>("batch", items, observations, outstanding);
            items.clear();
            observations.clear();
            outstanding.clear();
            payload.add(mask);
            assertEquals(original, frozen.results(), input);
            assertEquals(snapshot, frozen.completions(), input);
            assertEquals((mask & 2) != 0, frozen.executionExitConfirmed(), input);
            assertEquals(
                    (mask & 2) == 0 ? Collections.singletonMap("batch", 1) : Collections.emptyMap(),
                    frozen.unexitedExecutions(),
                    input);
            assertSame(payload, frozen.results().get(0).termination().value(), input);
            assertSame(original.get(2), frozen.failedTaskResult().orElse(null), input);
            assertEquals(
                    Map.of(
                            TaskTermination.Kind.SUCCESS,
                            1,
                            TaskTermination.Kind.FAILED,
                            1,
                            TaskTermination.Kind.CANCELLED,
                            1),
                    frozen.terminationKindCounts(),
                    input);
            assertThrows(
                    UnsupportedOperationException.class,
                    () -> frozen.completions().clear(),
                    input);
            assertReadOnly(frozen.results(), input);
        }
    }

    private static void assertReadOnly(List<?> list, String input) {
        assertThrows(UnsupportedOperationException.class, list::clear, input);
    }

    @Test
    void publicationFreezesReadinessAndReplacesOnlyTheOutcome() {
        var unit = TaskId.unit("run");
        List<ImmediateResult<Integer>> results = List.of(
                ImmediateResult.succeeded(8),
                ImmediateResult.succeeded(null),
                ImmediateResult.failed(FailureCause.userCodeFailure(new IllegalStateException())),
                ImmediateResult.cancelled(CancellationReason.cancelledByCaller("b"), new CancellationException()));
        for (var result : results) {
            for (Long handoff : new Long[] {null, -1L}) {
                var timing = TaskExitObservation.snapshot(
                        "t", unit, 2, -2, handoff, 0, 7, TaskTermination.success(4), 4, null);
                for (boolean ready : List.of(false, true)) {
                    var source = SettableFuture.<TaskExitObservation<Integer>>create();
                    if (ready) source.set(timing);
                    var frozen = ScopeExit.published(source, result, "observation failed");
                    if (!ready) {
                        source.set(timing);
                        assertThat(frozen).isNull();
                        continue;
                    }
                    assertThat(frozen).isNotNull();
                    for (var sample : List.of(frozen, TaskExitObservation.withResult(frozen, result))) {
                        assertThat(sample.unitId()).isSameAs(unit);
                        assertThat(sample.groupId()).isNull();
                        assertThat(sample.taskName()).isEqualTo("t");
                        assertThat(sample.taskIndex()).isEqualTo(2);
                        assertThat(sample.submitTimeNanos()).isEqualTo(-2);
                        assertThat(sample.handoffTimeNanos()).isEqualTo(handoff);
                        assertThat(sample.startTimeNanos()).isZero();
                        assertThat(sample.endTimeNanos()).isEqualTo(7);
                        assertThat(sample.termination()).isSameAs(result.termination());
                        assertThat(sample.result())
                                .isSameAs(result.termination().value());
                        assertThat(sample.failure()).isSameAs(result.throwable());
                    }
                    assertThat(timing.result()).isEqualTo(4);
                }
            }
        }
    }

    private static IntStream listenerMasks() {
        return IntStream.range(0, 1 << 4);
    }

    @ParameterizedTest
    @MethodSource("listenerMasks")
    void eachListenerRunsOnceOnItsOwnExecutorWithoutReopeningTheTask(int directMask) throws Exception {
        AtomicInteger entries = new AtomicInteger();
        ExecutionPhaseHintFuture<Integer> command = ExecutionPhaseHintFuture.create(entries::incrementAndGet);
        Task<Integer> task = Task.of("once", CancellationToken.create(), command);
        command.run();
        ListenableFuture<Integer> adapter = ImmediateResult.fromTask(task).asFuture();
        List<Integer> deliveries = new ArrayList<>();
        List<Integer> expected = new ArrayList<>();
        List<Runnable> deferred = new ArrayList<>();
        List<Integer> accepted = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            int id = i;
            boolean direct = (directMask & (1 << id)) != 0;
            adapter.addListener(() -> deliveries.add(id), action -> {
                accepted.add(id);
                if (direct) action.run();
                else deferred.add(action);
            });
            if (direct) expected.add(id);
            assertEquals(expected, deliveries);
            assertFalse(adapter.cancel(direct));
            assertEquals(1, Futures.getDone(adapter));
            assertEquals(i + 1, accepted.size());
        }
        assertEquals(List.of(0, 1, 2, 3), accepted);
        // Drain in reverse so an executor receiving a different listener fails at that step.
        int remaining = deferred.size();
        for (int id = 3; id >= 0; id--) {
            if ((directMask & (1 << id)) != 0) continue;
            expected.add(id);
            deferred.get(--remaining).run();
            assertEquals(expected, deliveries, "mask=" + directMask + " listener=" + id);
        }
        assertEquals(0, remaining);
        assertEquals(4, deliveries.size());
        assertEquals(1, entries.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aNestedUnfinishedSourceOutlivesOnlyItsOwnGroupExit(boolean reverse) throws Exception {
        try (AdoptedFutureFixture fixture = new AdoptedFutureFixture()) {
            Source first = new Source();
            Source second = new Source();
            first.refuse = true;
            second.refuse = true;
            TaskKey<TaskGroupResult<Void>> child = TaskKey.named("child");
            try {
                TaskGroupResult<Void> outer = fixture.runtime
                        .group("outer", AdoptedFutureFixture.LIMIT)
                        .par(
                                child,
                                fixture.par,
                                () -> fixture.runtime
                                        .groupInheriting("inner")
                                        .closeGrace(Duration.ZERO)
                                        .cancelOn(Futures.immediateVoidFuture())
                                        .adopt(AdoptedFutureFixture.A, first)
                                        .adopt(AdoptedFutureFixture.B, second)
                                        .runAll())
                        .runAll()
                        .orThrow();
                assertTrue(outer.executionExitConfirmed());
                assertTrue(outer.unexitedExecutions().isEmpty());
                TaskGroupResult<Void> nested =
                        verifyNotNull(outer.valuesOrThrow().valueOf(child));
                assertFalse(nested.executionExitConfirmed());
                assertEquals(Map.of("a", 1, "b", 1), nested.unexitedExecutions());
                assertTrue(nested.members().isEmpty());
                fixture.runtime.close();
                for (Source source : reverse ? List.of(second, first) : List.of(first, second)) {
                    assertFalse(fixture.runtime.awaitQuiescence(Duration.ZERO));
                    assertEquals(List.of(true), source.cancellations);
                    assertTrue(source.producer.set(AdoptedFutureFixture.A));
                }
                assertTrue(fixture.runtime.awaitQuiescence(Duration.ofSeconds(2)));
                assertEquals(Map.of("a", 1, "b", 1), nested.unexitedExecutions());
                assertTrue(nested.members().isEmpty());
                assertTrue(outer.executionExitConfirmed());
            } finally {
                first.producer.set(AdoptedFutureFixture.A);
                second.producer.set(AdoptedFutureFixture.B);
            }
        }
    }

    private static List<Arguments> bindingLifetimes() {
        List<Arguments> choices = new ArrayList<>();
        for (boolean revoke : new boolean[] {true, false}) {
            for (boolean shadow : new boolean[] {true, false}) {
                choices.add(Arguments.of(revoke, shadow));
            }
        }
        return choices;
    }

    @ParameterizedTest
    @MethodSource("bindingLifetimes")
    void failedPartialHandoffRevokesOnlyOptedInGrantsBeforeRethrowing(boolean revoke, boolean shadow) throws Exception {
        try (AdoptedFutureFixture fixture = new AdoptedFutureFixture()) {
            ScopeLocal<Object> grant = ScopeLocal.named("grant");
            Object expected = shadow ? AdoptedFutureFixture.B : AdoptedFutureFixture.A;
            ExecutorService worker = Executors.newSingleThreadExecutor();
            ExecutorService caller = Executors.newSingleThreadExecutor();
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CompletableFuture<ScopeContext> cleanup = new CompletableFuture<>();
            AssertionError error = new AssertionError("listener");
            ParId broken = ParId.of("broken");
            ExecutorService rejecting = new ForwardingExecutorService() {
                @Override
                protected ExecutorService delegate() {
                    return fixture.inline;
                }

                @Override
                public void execute(Runnable command) {
                    assertTrue(Uninterruptibles.awaitUninterruptibly(entered, 3, TimeUnit.SECONDS));
                    ((ListenableFuture<?>) command)
                            .addListener(
                                    () -> {
                                        throw error;
                                    },
                                    MoreExecutors.directExecutor());
                    throw new RejectedExecutionException("rejected");
                }
            };
            Source tail = new Source();
            try (ParRuntime scoped = ParRuntime.builder()
                    .register(AdoptedFutureFixture.DIRECT, worker)
                    .register(broken, rejecting)
                    .build()) {
                Future<?> outcome = caller.submit(() -> {
                    GroupStart start = scoped.group("partial", AdoptedFutureFixture.LIMIT)
                            .binding(grant, AdoptedFutureFixture.A)
                            .joinPolicy(JoinPolicy.AWAIT_ALL)
                            .closeGrace(Duration.ZERO);
                    if (revoke) {
                        start.revokeBindingsOnClose();
                    }
                    java.util.concurrent.Callable<Object> body = () -> {
                        try {
                            ScopeContext snapshot = ScopeContext.capture();
                            entered.countDown();
                            assertTrue(Uninterruptibles.awaitUninterruptibly(release, 8, TimeUnit.SECONDS));
                            if (revoke) {
                                assertThrows(IllegalStateException.class, grant::get);
                                assertThrows(IllegalStateException.class, grant::find);
                            } else {
                                assertSame(expected, grant.get());
                            }
                            assertEquals(!revoke, ScopeContext.capture().contains(grant));
                            cleanup.complete(snapshot);
                            return AdoptedFutureFixture.A;
                        } catch (Throwable failure) {
                            cleanup.completeExceptionally(failure);
                            throw failure;
                        }
                    };
                    GroupStep step = shadow
                            ? start.par(
                                    AdoptedFutureFixture.A,
                                    scoped.par(AdoptedFutureFixture.DIRECT),
                                    TaskOptions.inheritTimeout().binding(grant, AdoptedFutureFixture.B),
                                    body)
                            : start.par(AdoptedFutureFixture.A, scoped.par(AdoptedFutureFixture.DIRECT), body);
                    return step.par(AdoptedFutureFixture.B, scoped.par(broken), () -> AdoptedFutureFixture.B)
                            .adopt(AdoptedFutureFixture.C, tail)
                            .runAll();
                });
                assertSame(
                        error,
                        assertThrows(ExecutionException.class, () -> outcome.get(5, TimeUnit.SECONDS))
                                .getCause());
                assertEquals(List.of(true), tail.cancellations);
                assertTrue(tail.isCancelled());
                assertFalse(cleanup.isDone());
                release.countDown();
                assertSame(expected, cleanup.get(3, TimeUnit.SECONDS).get(grant));
                scoped.close();
                assertTrue(scoped.awaitQuiescence(Duration.ofSeconds(2)));
            } finally {
                release.countDown();
                worker.shutdownNow();
                caller.shutdownNow();
            }
        }
    }

    enum Role {
        MEMBER,
        ADOPTED,
        TERMINAL
    }

    @ParameterizedTest
    @EnumSource(Role.class)
    void aBusinessThrowableKeepsItsIdentityAndDeterminesEveryAggregateRead(Role role) {
        try (GroupSettlementFixture fixture = new GroupSettlementFixture()) {
            for (Throwable failure : List.of(
                    new IOException("checked"),
                    new InterruptedException("business"),
                    new TimeoutException("business"),
                    new CancellationException("business"),
                    new IllegalStateException("unchecked"),
                    new AssertionError("error"))) {
                String input = role + " " + failure.getClass().getName();
                TaskKey<Object> first = GroupSettlementFixture.KEYS.get(0);
                SettableFuture<Object> source = SettableFuture.create();
                GroupStep draft;
                if (role == Role.ADOPTED) {
                    assertTrue(source.setException(failure));
                    draft = fixture.runtime
                            .group("failure", GroupSettlementFixture.LIMIT)
                            .adopt(first, source);
                } else {
                    draft = fixture.runtime
                            .group("failure", GroupSettlementFixture.LIMIT)
                            .par(first, fixture.par, () -> {
                                if (role == Role.MEMBER) {
                                    throwBusiness(failure);
                                }
                                return first;
                            });
                }
                TaskGroupResult<Object> result = draft.combineValues(
                                GroupSettlementFixture.END, fixture.par, values -> {
                                    throwBusiness(failure);
                                    return null;
                                })
                        .runAll();
                ImmediateResult<Object> slot =
                        result.resultOf(role == Role.TERMINAL ? GroupSettlementFixture.END : first);
                assertEquals(
                        FailureCause.Kind.USER_CODE_FAILURE,
                        verifyNotNull(slot.failureCause()).kind(),
                        input);
                assertSame(failure, slot.throwable(), input);
                assertSame(
                        failure,
                        assertThrows(ExecutionException.class, slot::valueOrThrow, input)
                                .getCause(),
                        input);
                assertSame(slot, result.failedTaskResult().orElseThrow(), input);
                for (Executable read :
                        List.<Executable>of(result::terminalValueOrThrow, result::orThrow, result::valuesOrThrow)) {
                    if (failure instanceof RuntimeException || failure instanceof Error) {
                        assertSame(failure, assertThrows(failure.getClass(), read, input), input);
                    } else {
                        assertSame(
                                failure,
                                assertThrows(CompletionException.class, read, input)
                                        .getCause(),
                                input);
                    }
                }
            }
        }
    }

    private static void throwBusiness(Throwable failure) throws Exception {
        if (failure instanceof Error) {
            throw (Error) failure;
        }
        throw (Exception) failure;
    }

    @Test
    void lateExitAtFreezeCannotRewriteEitherCleanupOutcome() {
        for (boolean measured : List.of(false, true)) {
            for (boolean exited : List.of(false, true)) {
                for (boolean published : List.of(false, true)) {
                    checkExit(measured, exited, published);
                }
            }
        }
    }

    private static void checkExit(boolean measured, boolean exited, boolean published) {
        var trace = new ArrayList<String>();
        var bindings = new BindingLifetime();
        var tracker = ExecutionExitTracker.create(exited ? 0 : 1);
        var builder = ParRuntime.builder().announcements(message -> trace.add("warn closed=" + bindings.closed()));
        if (measured) builder.recordScopeLifecycleMetrics();
        try (var runtime = builder.build()) {
            var scope = new AbstractScope<Integer, Integer>(runtime, "flow", Kind.BATCH) {
                @Override
                ScopeExit<Integer, Integer> start(ParRuntime.Admission admission) {
                    trace.add("start " + runtime.snapshot().activeAdmissions());
                    return new ScopeExit<>(
                            "flow",
                            null,
                            Duration.ZERO,
                            tracker,
                            bindings,
                            () -> {
                                trace.add("decide " + runtime.snapshot().activeAdmissions());
                                return 42;
                            },
                            (budget, start) -> {
                                trace.add("cleanup " + budget);
                                return published;
                            },
                            value -> {
                                trace.add("freeze closed=" + bindings.closed());
                                if (!exited) tracker.release();
                                return value;
                            });
                }
            };
            int result = scope.run(
                    (counts, value, timing) -> trace.add("record closed=" + bindings.closed() + " result=" + value));
            assertThat(result).isEqualTo(42);
            assertThat(bindings.closed()).isTrue();
            assertThat(tracker.isDone()).isTrue();
            List<String> expected = new ArrayList<>(List.of("start 1", "decide 0", "cleanup 0", "freeze closed=false"));
            if (!exited || !published) expected.add("warn closed=true");
            if (measured) expected.add("record closed=true result=42");
            assertThat(trace)
                    .as("measured=%s exited=%s published=%s", measured, exited, published)
                    .isEqualTo(expected);
            if (!measured) return;
            var metrics = runtime.scopeLifecycleMetrics().scope(Kind.BATCH);
            WaitOutcome outcome = exited
                    ? (published ? WaitOutcome.CONFIRMED : WaitOutcome.PUBLICATION_UNCONFIRMED)
                    : (published ? WaitOutcome.EXIT_UNCONFIRMED : WaitOutcome.BOTH_UNCONFIRMED);
            for (var candidate : WaitOutcome.values()) {
                assertThat(metrics.cleanupWaits(Path.NORMAL, candidate)).isEqualTo(outcome == candidate ? 1 : 0);
                assertThat(metrics.cleanupWaits(Path.RECOVERY, candidate)).isZero();
            }
        }
    }

    private enum FailurePoint {
        DECISION,
        CLEANUP,
        FREEZE
    }

    @Test
    void aThrownStageRevokesOnlyOwnedBindingsAndNeverRecordsAResult() {
        for (FailurePoint stage : FailurePoint.values()) {
            for (boolean revoke : List.of(false, true)) {
                var options = BatchOptions.inheritTimeout("flow");
                var bindings = (revoke ? options.revokeBindingsOnClose() : options).openBindings();
                var failure = new IllegalStateException(stage.name());
                List<String> events = new ArrayList<>();
                try (var runtime = ParRuntime.builder().recordTimings().build()) {
                    var scope = new AbstractScope<Integer, Integer>(runtime, "flow", Kind.BATCH) {
                        @Override
                        ScopeExit<Integer, Integer> start(ParRuntime.Admission admission) {
                            return new ScopeExit<>(
                                    "flow",
                                    null,
                                    Duration.ZERO,
                                    ExecutionExitTracker.empty(),
                                    bindings,
                                    () -> {
                                        events.add("decision");
                                        if (stage == FailurePoint.DECISION) throw failure;
                                        return 1;
                                    },
                                    (budget, start) -> {
                                        events.add("cleanup");
                                        if (stage == FailurePoint.CLEANUP) throw failure;
                                        return true;
                                    },
                                    value -> {
                                        events.add("freeze");
                                        throw failure;
                                    });
                        }
                    };
                    assertThatThrownBy(() -> scope.run((counts, result, timing) -> events.add("record")))
                            .isSameAs(failure);
                    assertThat(bindings.closed()).isEqualTo(revoke);
                    assertThat(events)
                            .as("stage=%s", stage)
                            .isEqualTo(
                                    stage == FailurePoint.FREEZE
                                            ? List.of("decision", "cleanup", "freeze")
                                            : List.of("decision", "cleanup"));
                    assertThat(runtime.stats().completedScopes()).isZero();
                }
            }
        }
    }

    @Test
    void explicitGraceOverridesTheFiniteBudgetEvenWhenTheRemainingDistanceSaturates() {
        for (long deadline : DeadlineCases.EDGES) {
            Clock domain = new Clock();
            for (long now : DeadlineCases.EDGES) {
                domain.now = now;
                CancellationToken token = new CancellationToken(null, deadline, domain);
                String input = "deadline=" + deadline + " now=" + now;
                for (Duration grace : Arrays.asList(
                        null, Duration.ZERO, Duration.ofNanos(7), Duration.ofSeconds(DeadlineCases.MAX))) {
                    long configured = grace == null
                            ? 0
                            : BigInteger.valueOf(grace.getSeconds())
                                    .multiply(BigInteger.TEN.pow(9))
                                    .add(BigInteger.valueOf(grace.getNano()))
                                    .min(BigInteger.valueOf(DeadlineCases.MAX))
                                    .longValueExact();
                    long expected = grace != null || deadline == DeadlineCases.MAX
                            ? configured
                            : DeadlineCases.distance(deadline, now);
                    assertEquals(
                            expected,
                            ExecutionExitTracker.closeGraceBudgetNanos(grace, token),
                            input + " grace=" + grace);
                    assertEquals(
                            configured,
                            ExecutionExitTracker.closeGraceBudgetNanos(grace, null),
                            input + " grace=" + grace);
                }
            }
        }
    }
}
