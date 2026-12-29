package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.AdoptedFutureFixture.Source;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Delayed;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RunnableScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Properties of {@code design/task-group-adopted-futures.md}. */
class AdoptedFuturePropertyTest {
    enum Handoff {
        REFUSE,
        RETAIN,
        SUCCESS,
        FAILURE
    }

    @ParameterizedTest
    @EnumSource(Handoff.class)
    void registrationFailureCanOnlyReplaceAPendingOutcome(Handoff handoff) throws Exception {
        try (AdoptedFutureFixture fixture = new AdoptedFutureFixture()) {
            for (JoinPolicy policy : JoinPolicy.values()) {
                for (boolean cancelled : new boolean[] {true, false}) {
                    String scenario = handoff + " policy=" + policy + " cancelled=" + cancelled;
                    IllegalStateException refusal = new IllegalStateException("refused");
                    IOException failed = new IOException("source");
                    AtomicInteger registrations = new AtomicInteger();
                    AtomicInteger sibling = new AtomicInteger();
                    Source source = new Source() {
                        @Override
                        public void addListener(Runnable action, Executor executor) {
                            registrations.incrementAndGet();
                            if (handoff != Handoff.REFUSE) {
                                super.addListener(action, executor);
                            }
                            if (handoff == Handoff.SUCCESS) {
                                producer.set(AdoptedFutureFixture.A);
                            } else if (handoff == Handoff.FAILURE) {
                                producer.setException(failed);
                            }
                            throw refusal;
                        }
                    };
                    GroupStart start = fixture.runtime
                            .group("handoff", AdoptedFutureFixture.LIMIT)
                            .joinPolicy(policy);
                    if (cancelled) {
                        start.cancelOn(Futures.immediateVoidFuture());
                    }
                    TaskGroupResult<Void> result = start.adopt(AdoptedFutureFixture.A, source)
                            .par(AdoptedFutureFixture.B, fixture.par, sibling::incrementAndGet)
                            .runAll();
                    boolean rejected = handoff == Handoff.REFUSE || handoff == Handoff.RETAIN;
                    assertEquals(1, registrations.get(), scenario);
                    assertEquals(cancelled || rejected ? List.of(true) : List.of(), source.cancellations, scenario);
                    assertEquals(
                            !cancelled && (handoff == Handoff.SUCCESS || policy == JoinPolicy.AWAIT_ALL) ? 1 : 0,
                            sibling.get(),
                            scenario);
                    assertTrue(result.executionExitConfirmed(), scenario);
                    if (cancelled) {
                        assertEquals(
                                CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                                verifyNotNull(result.resultOf(AdoptedFutureFixture.A)
                                                .cancellationReason())
                                        .kind(),
                                scenario);
                    } else if (rejected) {
                        assertEquals(
                                FailureCause.Kind.SUBMISSION_REJECTED,
                                verifyNotNull(result.resultOf(AdoptedFutureFixture.A)
                                                .failureCause())
                                        .kind(),
                                scenario);
                        assertInstanceOf(
                                SubmissionException.class,
                                result.resultOf(AdoptedFutureFixture.A).throwable(),
                                scenario);
                        assertSame(
                                refusal,
                                verifyNotNull(result.resultOf(AdoptedFutureFixture.A)
                                                .throwable())
                                        .getCause(),
                                scenario);
                    } else if (handoff == Handoff.SUCCESS) {
                        assertSame(
                                AdoptedFutureFixture.A,
                                result.resultOf(AdoptedFutureFixture.A).valueOrThrow(),
                                scenario);
                    } else {
                        assertSame(
                                failed, result.resultOf(AdoptedFutureFixture.A).throwable(), scenario);
                        assertEquals(
                                FailureCause.Kind.USER_CODE_FAILURE,
                                verifyNotNull(result.resultOf(AdoptedFutureFixture.A)
                                                .failureCause())
                                        .kind(),
                                scenario);
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"accept", "retain", "settle"})
    void repeatedNotificationsReleaseOnlyTheirOwnSlotAndNeverPatchFrozenResults(String retry) throws Exception {
        try (AdoptedFutureFixture fixture = new AdoptedFutureFixture()) {
            IllegalStateException refusal = new IllegalStateException("first registration");
            AtomicInteger calls = new AtomicInteger();
            Source rejected = new Source() {
                @Override
                public void addListener(Runnable action, Executor executor) {
                    if (calls.incrementAndGet() == 1) {
                        super.addListener(action, executor);
                        throw refusal;
                    }
                    if (retry.equals("settle")) {
                        producer.set(AdoptedFutureFixture.A);
                    } else {
                        super.addListener(action, executor);
                    }
                    if (!retry.equals("accept")) {
                        throw new IllegalStateException("second registration");
                    }
                }
            };
            Source sibling = new Source();
            rejected.refuse = true;
            sibling.refuse = true;
            try (TaskGroup<Object> group = fixture.runtime
                    .groupDraft("retry", AdoptedFutureFixture.LIMIT)
                    .closeGrace(Duration.ZERO)
                    .adopt(AdoptedFutureFixture.A, rejected)
                    .adopt(AdoptedFutureFixture.B, sibling)
                    .combine(AdoptedFutureFixture.C, fixture.par, values -> AdoptedFutureFixture.C)
                    .submitAll()) {
                assertTrue(group.convergenceFuture().isDone());
                TaskGroupResult<Object> result = group.finish();
                assertEquals(2, calls.get());
                assertSame(
                        refusal,
                        verifyNotNull(result.resultOf(AdoptedFutureFixture.A).throwable())
                                .getCause());
                assertEquals(List.of(true), sibling.cancellations);
                assertEquals(List.of(true), rejected.cancellations);
                assertEquals(
                        CancellationReason.Kind.ABORTED_BY_FAIL_FAST,
                        verifyNotNull(result.resultOf(AdoptedFutureFixture.B).cancellationReason())
                                .kind());
                assertEquals(
                        CancellationReason.Kind.ABORTED_BY_FAIL_FAST,
                        verifyNotNull(result.resultOf(AdoptedFutureFixture.C).cancellationReason())
                                .kind());
                Map<String, Integer> unfinished = retry.equals("settle") ? Map.of("b", 1) : Map.of("a", 1, "b", 1);
                checkFrozen(result, unfinished);
                fixture.runtime.close();
                if (!retry.equals("settle")) {
                    assertTrue(rejected.producer.set(AdoptedFutureFixture.A));
                }
                assertFalse(group.awaitExecutionExit(Duration.ZERO));
                assertFalse(fixture.runtime.awaitQuiescence(Duration.ZERO));
                assertTrue(sibling.producer.set(AdoptedFutureFixture.B));
                assertTrue(group.awaitExecutionExit(Duration.ZERO));
                assertTrue(fixture.runtime.awaitQuiescence(Duration.ofSeconds(2)));
                assertEquals(2, calls.get());
                assertSame(
                        refusal,
                        verifyNotNull(result.resultOf(AdoptedFutureFixture.A).throwable())
                                .getCause());
                checkFrozen(result, unfinished);
            } finally {
                rejected.producer.set(AdoptedFutureFixture.A);
                sibling.producer.set(AdoptedFutureFixture.B);
            }
        }
    }

    private static void checkFrozen(TaskGroupResult<?> result, Map<String, Integer> unfinished) {
        assertFalse(result.executionExitConfirmed());
        assertEquals(unfinished, result.unexitedExecutions());
        assertEquals(2, result.results().size());
        assertEquals(
                Map.of(TaskTermination.Kind.FAILED, 1, TaskTermination.Kind.CANCELLED, 2),
                result.terminationKindCounts());
        for (String name : unfinished.keySet()) {
            assertFalse(result.members().containsKey(name));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sourceListenerErrorsCannotStrandAnotherSlot(boolean request) throws Exception {
        try (AdoptedFutureFixture fixture = new AdoptedFutureFixture()) {
            for (int broken = 0; broken < 2; broken++) {
                List<Source> sources = List.of(new Source(), new Source());
                AtomicInteger calls = new AtomicInteger();
                sources.get(broken)
                        .addListener(
                                () -> {
                                    calls.incrementAndGet();
                                    throw new AssertionError("earlier listener");
                                },
                                MoreExecutors.directExecutor());
                SettableFuture<Object> signal = SettableFuture.create();
                SettableFuture<Object> cause = SettableFuture.create();
                IOException failure = new IOException("sibling");
                try (TaskGroup<Void> group = fixture.runtime
                        .groupDraft("cascade", AdoptedFutureFixture.LIMIT)
                        .cancelOn(signal)
                        .adopt(AdoptedFutureFixture.A, sources.get(0))
                        .adopt(AdoptedFutureFixture.B, sources.get(1))
                        .adopt(AdoptedFutureFixture.C, cause)
                        .submitAll()) {
                    if (request) {
                        assertTrue(signal.set(AdoptedFutureFixture.C));
                    } else {
                        assertTrue(cause.setException(failure));
                    }
                    TaskGroupReport report = group.convergenceFuture().get(2, TimeUnit.SECONDS);
                    assertEquals(1, calls.get());
                    if (request) {
                        assertEquals(
                                CancellationReason.Kind.CANCELLED_BY_CALLER,
                                verifyNotNull(report.termination().cancellationReason())
                                        .kind());
                    } else {
                        assertSame(failure, report.termination().failure());
                    }
                    for (Source source : sources) {
                        assertEquals(List.of(true), source.cancellations);
                        assertTrue(source.isCancelled());
                    }
                    assertTrue(group.awaitExecutionExit(Duration.ZERO));
                    assertTrue(group.finish().executionExitConfirmed());
                }
            }
            fixture.runtime.close();
            assertTrue(fixture.runtime.awaitQuiescence(Duration.ofSeconds(2)));
        }
    }

    private static List<Arguments> connectionOutcomes() {
        List<Arguments> outcomes = new ArrayList<>();
        for (boolean preCancelled : new boolean[] {false, true}) {
            for (TaskTermination.Kind kind : TaskTermination.Kind.values()) {
                outcomes.add(Arguments.of(preCancelled, kind));
            }
        }
        return outcomes;
    }

    private static long nextTick(long previous) {
        // Disjoint time windows rule out using the same timestamp for connection and settlement.
        for (int attempt = 0; attempt < 1_000_000; attempt++) {
            long now = System.nanoTime();
            if (now - previous > 0) {
                return now;
            }
        }
        throw new AssertionError("monotonic clock did not advance");
    }

    private static void assertInWindow(String event, long before, long observed, long after) {
        assertTrue(
                observed - before >= 0 && after - observed >= 0,
                () -> event + " at " + observed + " outside [" + before + ", " + after + "]");
    }

    @ParameterizedTest
    @MethodSource("connectionOutcomes")
    void convergenceTimesAreFixedEvenWhenCancellationPrecedesConnection(boolean preCancelled, TaskTermination.Kind kind)
            throws Exception {
        try (AdoptedFutureFixture fixture = new AdoptedFutureFixture()) {
            Source source = new Source();
            source.refuse = true;
            GroupDraft.Start start = fixture.runtime
                    .groupDraft("times", AdoptedFutureFixture.LIMIT)
                    .closeGrace(Duration.ZERO);
            if (preCancelled) {
                start.cancelOn(Futures.immediateVoidFuture());
            }
            GroupDraft.Step draft = start.adopt(AdoptedFutureFixture.A, source);
            long beforeConnection = System.nanoTime();
            try (TaskGroup<Void> group = draft.submitAll()) {
                long afterConnection = System.nanoTime();
                assertEquals(preCancelled, group.convergenceFuture().isDone());
                assertFalse(group.awaitExecutionExit(Duration.ZERO));
                IOException failure = new IOException("source");
                long beforeSettlement = nextTick(afterConnection);
                switch (kind) {
                    case SUCCESS:
                        assertTrue(source.producer.set(AdoptedFutureFixture.A));
                        break;
                    case FAILED:
                        assertTrue(source.producer.setException(failure));
                        break;
                    case CANCELLED:
                        assertTrue(source.producer.cancel(false));
                        break;
                }
                long afterSettlement = System.nanoTime();
                TaskGroupReport report = group.convergenceFuture().get(2, TimeUnit.SECONDS);
                assertTrue(group.awaitExecutionExit(Duration.ZERO));
                TaskGroupResult<Void> result = group.finish();
                TaskExitObservation<?> initial = verifyNotNull(report.members().get(AdoptedFutureFixture.A.name()));
                TaskExitObservation<?> published =
                        verifyNotNull(result.members().get(AdoptedFutureFixture.A.name()));
                assertNotEquals(0L, published.startTimeNanos());
                assertNotEquals(0L, published.endTimeNanos());
                assertInWindow("connection", beforeConnection, published.startTimeNanos(), afterConnection);
                assertInWindow("settlement", beforeSettlement, published.endTimeNanos(), afterSettlement);
                assertEquals(preCancelled ? 0L : published.startTimeNanos(), initial.startTimeNanos());
                assertEquals(preCancelled ? 0L : published.endTimeNanos(), initial.endTimeNanos());
                assertEquals(
                        !preCancelled && kind == TaskTermination.Kind.SUCCESS,
                        result.resultOf(AdoptedFutureFixture.A).successful());
                assertEquals(
                        preCancelled ? TaskTermination.Kind.CANCELLED : kind,
                        result.resultOf(AdoptedFutureFixture.A).termination().kind());
                if (preCancelled || kind == TaskTermination.Kind.CANCELLED) {
                    assertEquals(
                            preCancelled
                                    ? CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE
                                    : CancellationReason.Kind.CANCELLED_BY_CALLER,
                            verifyNotNull(result.resultOf(AdoptedFutureFixture.A)
                                            .cancellationReason())
                                    .kind());
                } else if (kind == TaskTermination.Kind.FAILED) {
                    assertSame(failure, result.resultOf(AdoptedFutureFixture.A).throwable());
                } else {
                    assertSame(
                            AdoptedFutureFixture.A,
                            result.resultOf(AdoptedFutureFixture.A).valueOrThrow());
                }
            } finally {
                source.producer.set(AdoptedFutureFixture.A);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"success", "failure", "request"})
    void evenLateAliasedValuesRemainOwnedByTheApplication(String outcome) throws Exception {
        try (AdoptedFutureFixture fixture = new AdoptedFutureFixture()) {
            AtomicInteger closes = new AtomicInteger();
            AutoCloseable resource = closes::incrementAndGet;
            Source late = new Source();
            late.refuse = true;
            SettableFuture<Object> request = SettableFuture.create();
            SettableFuture<Object> deciding = SettableFuture.create();
            try (TaskGroup<Void> group = fixture.runtime
                    .groupDraft("resources", AdoptedFutureFixture.LIMIT)
                    .closeGrace(Duration.ZERO)
                    .cancelOn(request)
                    .adopt(AdoptedFutureFixture.A, Futures.immediateFuture(resource))
                    .adopt(AdoptedFutureFixture.B, late)
                    .adopt(AdoptedFutureFixture.C, deciding)
                    .submitAll()) {
                if (outcome.equals("success")) {
                    assertTrue(late.producer.set(resource));
                    assertTrue(deciding.set(resource));
                } else if (outcome.equals("request")) {
                    assertTrue(request.set(AdoptedFutureFixture.C));
                } else {
                    assertTrue(deciding.setException(new IOException("sibling")));
                }
                assertTrue(group.convergenceFuture().isDone());
                TaskGroupResult<Void> result = group.finish();
                assertSame(resource, result.resultOf(AdoptedFutureFixture.A).valueOrThrow());
                if (outcome.equals("success")) {
                    assertSame(resource, result.resultOf(AdoptedFutureFixture.B).valueOrThrow());
                } else {
                    assertEquals(Map.of("b", 1), result.unexitedExecutions());
                    assertTrue(late.producer.set(resource));
                    assertFalse(result.resultOf(AdoptedFutureFixture.B).successful());
                }
                fixture.runtime.close();
                assertTrue(fixture.runtime.awaitQuiescence(Duration.ofSeconds(2)));
                assertEquals(0, closes.get());
            } finally {
                late.producer.set(resource);
                resource.close();
            }
            assertEquals(1, closes.get());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"wrapped", "absent", "cancelled"})
    void interruptedReadRetriesWithoutChangingTheSelectedFailure(String detail) {
        try (AdoptedFutureFixture fixture = new AdoptedFutureFixture()) {
            checkInterruptedRead(fixture, detail, false);
            checkInterruptedRead(fixture, detail, true);
        }
    }

    private static void checkInterruptedRead(AdoptedFutureFixture fixture, String detail, boolean incoming) {
        IOException cause = new IOException("checked");
        ExecutionException wrapper = new ExecutionException(detail.equals("absent") ? null : cause);
        List<Boolean> readFlags = new ArrayList<>();
        Source source = new Source() {
            @Override
            public Object get() throws ExecutionException, InterruptedException {
                readFlags.add(Thread.currentThread().isInterrupted());
                if (readFlags.size() == 1) {
                    if (incoming) {
                        // A completed Guava future still consumes a pre-existing interrupt.
                        return verifyNotNull(super.get());
                    }
                    throw new InterruptedException("retry");
                }
                if (readFlags.size() > 2) {
                    throw new AssertionError("unexpected read after the selected failure");
                }
                if (detail.equals("cancelled")) {
                    throw new CancellationException("read");
                }
                throw wrapper;
            }
        };
        assertTrue(source.producer.set(AdoptedFutureFixture.A));
        try {
            if (incoming) {
                Thread.currentThread().interrupt();
            }
            TaskGroupResult<Object> result = fixture.runtime
                    .group("read", AdoptedFutureFixture.LIMIT)
                    .adopt(AdoptedFutureFixture.A, source)
                    .combine(AdoptedFutureFixture.B, fixture.par, values -> AdoptedFutureFixture.B)
                    .runAll();
            assertEquals(2, readFlags.size());
            assertEquals(List.of(incoming, false), readFlags, "restore interruption only after the foreign read");
            assertTrue(Thread.currentThread().isInterrupted());
            if (detail.equals("cancelled")) {
                assertEquals(
                        CancellationReason.Kind.CANCELLED_BY_CALLER,
                        verifyNotNull(result.resultOf(AdoptedFutureFixture.A).cancellationReason())
                                .kind());
                assertThrows(CancellationException.class, result::terminalValueOrThrow);
            } else {
                Throwable expected = detail.equals("absent") ? wrapper : cause;
                assertSame(expected, result.resultOf(AdoptedFutureFixture.A).throwable());
                assertSame(
                        expected,
                        assertThrows(CompletionException.class, result::valuesOrThrow)
                                .getCause());
                assertSame(
                        expected,
                        assertThrows(CompletionException.class, result::terminalValueOrThrow)
                                .getCause());
                assertSame(
                        expected,
                        assertThrows(CompletionException.class, result::orThrow).getCause());
            }
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    private static final class Scheduled extends GroupDraftFixture.Source implements RunnableScheduledFuture<Object> {
        int checks;
        BooleanSupplier query = () -> true;

        @Override
        public boolean isPeriodic() {
            checks++;
            return query.getAsBoolean();
        }

        @Override
        public void run() {
            throw new AssertionError("source executed");
        }

        @Override
        public long getDelay(TimeUnit unit) {
            return 0;
        }

        @Override
        public int compareTo(Delayed other) {
            throw new AssertionError("source compared");
        }
    }

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @ValueSource(strings = {"append", "combine", "submit", "retry"})
    void periodicityIsCheckedOnlyAfterValidationAndCannotReviveAnOldStage(String action) {
        try (GroupDraftFixture fixture = new GroupDraftFixture()) {
            Scheduled source = new Scheduled();
            GroupStart start = fixture.runtime.group("scheduled", GroupDraftFixture.LIMIT);
            GroupStep step = start.par(GroupDraftFixture.A, fixture.par, () -> GroupDraftFixture.A);
            assertThrows(IllegalStateException.class, () -> start.adopt(GroupDraftFixture.B, source));
            assertThrows(IllegalArgumentException.class, () -> step.adopt(GroupDraftFixture.A, fixture.par, source));
            assertEquals(0, source.checks);
            assertThrows(UnsupportedOperationException.class, () -> step.adopt(GroupDraftFixture.B, source));
            assertEquals(1, source.checks);
            assertEquals(0, source.listeners);
            assertTrue(source.cancellations.isEmpty());
            AtomicReference<Supplier<TaskGroupResult<?>>> submission = new AtomicReference<>();
            source.query = () -> {
                switch (action) {
                    case "append":
                        submission.set(step.par(GroupDraftFixture.B, fixture.par, () -> GroupDraftFixture.B)::runAll);
                        break;
                    case "combine":
                        submission.set(
                                step.combine(GroupDraftFixture.B, fixture.par, values -> GroupDraftFixture.B)::runAll);
                        break;
                    case "submit":
                        TaskGroupResult<?> consumed = step.runAll();
                        submission.set(() -> consumed);
                        break;
                    case "retry":
                        break;
                    default:
                        throw new AssertionError(action);
                }
                return false;
            };
            if (action.equals("retry")) {
                source.succeed(GroupDraftFixture.B);
                submission.set(step.adopt(GroupDraftFixture.B, fixture.par, source)::runAll);
            } else {
                assertThrows(IllegalStateException.class, () -> step.adopt(GroupDraftFixture.B, fixture.par, source));
                assertFalse(source.isDone());
            }
            TaskGroupResult<?> result = verifyNotNull(submission.get()).get();
            assertEquals(2, source.checks);
            assertEquals(action.equals("retry") ? 1 : 0, source.listeners);
            assertTrue(source.cancellations.isEmpty());
            assertSame(GroupDraftFixture.A, result.orThrow().valuesOrThrow().valueOf(GroupDraftFixture.A));
            if (!action.equals("submit")) {
                assertSame(
                        GroupDraftFixture.B,
                        result.resultOf(GroupDraftFixture.B).termination().value());
            }
        }
    }

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    void preparationRollbackOnlyWaitsForTheAttachedPrefix(int prefix) throws Exception {
        try (GroupDraftFixture fixture = new GroupDraftFixture()) {
            List<GroupDraftFixture.Source> sources = List.of(
                    new GroupDraftFixture.Source(), new GroupDraftFixture.Source(), new GroupDraftFixture.Source());
            sources.forEach(source -> source.refuse = true);
            AtomicInteger entered = new AtomicInteger();
            Par broken = spy(fixture.par);
            IllegalStateException failure = new IllegalStateException("preparation failed");
            doThrow(failure).when(broken).executorRuntime();
            GroupStep step = fixture.runtime
                    .group("rollback", GroupDraftFixture.LIMIT)
                    .par(GroupDraftFixture.A, prefix == 0 ? broken : fixture.par, entered::incrementAndGet);
            for (int i = 0; i < sources.size(); i++) {
                step = step.adopt(TaskKey.named("source" + i), sources.get(i))
                        .par(
                                TaskKey.named("body" + i),
                                prefix == i + 1 ? broken : fixture.par,
                                entered::incrementAndGet);
            }
            CombinedGroupStep<Object> combined =
                    step.combine(GroupDraftFixture.END, fixture.par, values -> entered.incrementAndGet());
            try {
                assertSame(failure, assertThrows(IllegalStateException.class, combined::runAll));
                assertEquals(0, entered.get());
                fixture.runtime.close();
                for (int i = 0; i < sources.size(); i++) {
                    GroupDraftFixture.Source source = sources.get(i);
                    assertEquals(List.of(true), source.cancellations);
                    assertEquals(i < prefix ? 1 : 0, source.listeners);
                    if (i < prefix) {
                        assertFalse(fixture.runtime.awaitQuiescence(Duration.ZERO));
                        source.succeed(i);
                    } else {
                        assertFalse(source.isDone());
                    }
                }
                assertTrue(fixture.runtime.awaitQuiescence(Duration.ofSeconds(2)));
            } finally {
                for (GroupDraftFixture.Source source : sources) {
                    if (!source.isDone()) {
                        source.succeed(GroupDraftFixture.A);
                    }
                }
            }
        }
    }
}
