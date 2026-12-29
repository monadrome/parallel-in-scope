package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.junit.jupiter.api.Assertions.*;

import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class GroupAdoptionPropertyTest {
    private static final Duration LIMIT = Duration.ofSeconds(10);
    private static final ParId DIRECT = ParId.of("direct");
    private static final TaskKey<Object> A = TaskKey.named("a");
    private static final TaskKey<Object> B = TaskKey.named("b");
    private static final TaskKey<Object> C = TaskKey.named("c");
    private final ExecutorService inline = MoreExecutors.newDirectExecutorService();
    private final ParRuntime runtime =
            ParRuntime.builder().register(DIRECT, inline).build();
    private final Par par = runtime.par(DIRECT);

    @AfterEach
    void shutDown() {
        runtime.close();
        inline.shutdownNow();
    }

    private static class Source extends SimpleForwardingListenableFuture<Object> {
        final SettableFuture<Object> producer;
        final List<Boolean> cancellations = new ArrayList<>();
        boolean refuse;

        Source() {
            this(SettableFuture.create());
        }

        Source(SettableFuture<Object> producer) {
            super(producer);
            this.producer = producer;
        }

        @Override
        public boolean cancel(boolean interrupt) {
            cancellations.add(interrupt);
            return !refuse && super.cancel(interrupt);
        }
    }

    enum Handoff {
        REFUSE,
        RETAIN,
        SUCCESS,
        FAILURE
    }

    @ParameterizedTest
    @EnumSource(Handoff.class)
    void registrationFailureCanOnlyReplaceAPendingOutcome(Handoff handoff) throws Exception {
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
                            producer.set(A);
                        } else if (handoff == Handoff.FAILURE) {
                            producer.setException(failed);
                        }
                        throw refusal;
                    }
                };
                GroupStart start = runtime.group("handoff", LIMIT).joinPolicy(policy);
                if (cancelled) {
                    start.cancelOn(Futures.immediateVoidFuture());
                }
                TaskGroupResult<Void> result = start.adopt(A, source)
                        .par(B, par, sibling::incrementAndGet)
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
                            verifyNotNull(result.resultOf(A).cancellationReason())
                                    .kind(),
                            scenario);
                } else if (rejected) {
                    assertEquals(
                            FailureCause.Kind.SUBMISSION_REJECTED,
                            verifyNotNull(result.resultOf(A).failureCause()).kind(),
                            scenario);
                    assertInstanceOf(
                            SubmissionException.class, result.resultOf(A).throwable(), scenario);
                    assertSame(
                            refusal,
                            verifyNotNull(result.resultOf(A).throwable()).getCause(),
                            scenario);
                } else if (handoff == Handoff.SUCCESS) {
                    assertSame(A, result.resultOf(A).valueOrThrow(), scenario);
                } else {
                    assertSame(failed, result.resultOf(A).throwable(), scenario);
                    assertEquals(
                            FailureCause.Kind.USER_CODE_FAILURE,
                            verifyNotNull(result.resultOf(A).failureCause()).kind(),
                            scenario);
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"accept", "retain", "settle"})
    void repeatedNotificationsReleaseOnlyTheirOwnSlotAndNeverPatchFrozenResults(String retry) throws Exception {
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
                    producer.set(A);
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
        try (TaskGroup<Object> group = runtime.groupDraft("retry", LIMIT)
                .closeGrace(Duration.ZERO)
                .adopt(A, rejected)
                .adopt(B, sibling)
                .combine(C, par, values -> C)
                .submitAll()) {
            assertTrue(group.convergenceFuture().isDone());
            TaskGroupResult<Object> result = group.finish();
            assertEquals(2, calls.get());
            assertSame(refusal, verifyNotNull(result.resultOf(A).throwable()).getCause());
            assertEquals(List.of(true), sibling.cancellations);
            assertEquals(List.of(true), rejected.cancellations);
            assertEquals(
                    CancellationReason.Kind.ABORTED_BY_FAIL_FAST,
                    verifyNotNull(result.resultOf(B).cancellationReason()).kind());
            assertEquals(
                    CancellationReason.Kind.ABORTED_BY_FAIL_FAST,
                    verifyNotNull(result.resultOf(C).cancellationReason()).kind());
            Map<String, Integer> unfinished = retry.equals("settle") ? Map.of("b", 1) : Map.of("a", 1, "b", 1);
            checkFrozen(result, unfinished);
            runtime.close();
            if (!retry.equals("settle")) {
                assertTrue(rejected.producer.set(A));
            }
            assertFalse(group.awaitExecutionExit(Duration.ZERO));
            assertFalse(runtime.awaitQuiescence(Duration.ZERO));
            assertTrue(sibling.producer.set(B));
            assertTrue(group.awaitExecutionExit(Duration.ZERO));
            assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(2)));
            assertEquals(2, calls.get());
            assertSame(refusal, verifyNotNull(result.resultOf(A).throwable()).getCause());
            checkFrozen(result, unfinished);
        } finally {
            rejected.producer.set(A);
            sibling.producer.set(B);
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
            try (TaskGroup<Void> group = runtime.groupDraft("cascade", LIMIT)
                    .cancelOn(signal)
                    .adopt(A, sources.get(0))
                    .adopt(B, sources.get(1))
                    .adopt(C, cause)
                    .submitAll()) {
                if (request) {
                    assertTrue(signal.set(C));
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
        runtime.close();
        assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(2)));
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
        Source source = new Source();
        source.refuse = true;
        GroupDraft.Start start = runtime.groupDraft("times", LIMIT).closeGrace(Duration.ZERO);
        if (preCancelled) {
            start.cancelOn(Futures.immediateVoidFuture());
        }
        GroupDraft.Step draft = start.adopt(A, source);
        long beforeConnection = System.nanoTime();
        try (TaskGroup<Void> group = draft.submitAll()) {
            long afterConnection = System.nanoTime();
            assertEquals(preCancelled, group.convergenceFuture().isDone());
            assertFalse(group.awaitExecutionExit(Duration.ZERO));
            IOException failure = new IOException("source");
            long beforeSettlement = nextTick(afterConnection);
            switch (kind) {
                case SUCCESS:
                    assertTrue(source.producer.set(A));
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
            TaskExitObservation<?> initial = verifyNotNull(report.members().get(A.name()));
            TaskExitObservation<?> published = verifyNotNull(result.members().get(A.name()));
            assertNotEquals(0L, published.startTimeNanos());
            assertNotEquals(0L, published.endTimeNanos());
            assertInWindow("connection", beforeConnection, published.startTimeNanos(), afterConnection);
            assertInWindow("settlement", beforeSettlement, published.endTimeNanos(), afterSettlement);
            assertEquals(preCancelled ? 0L : published.startTimeNanos(), initial.startTimeNanos());
            assertEquals(preCancelled ? 0L : published.endTimeNanos(), initial.endTimeNanos());
            assertEquals(
                    !preCancelled && kind == TaskTermination.Kind.SUCCESS,
                    result.resultOf(A).successful());
            assertEquals(
                    preCancelled ? TaskTermination.Kind.CANCELLED : kind,
                    result.resultOf(A).termination().kind());
            if (preCancelled || kind == TaskTermination.Kind.CANCELLED) {
                assertEquals(
                        preCancelled
                                ? CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE
                                : CancellationReason.Kind.CANCELLED_BY_CALLER,
                        verifyNotNull(result.resultOf(A).cancellationReason()).kind());
            } else if (kind == TaskTermination.Kind.FAILED) {
                assertSame(failure, result.resultOf(A).throwable());
            } else {
                assertSame(A, result.resultOf(A).valueOrThrow());
            }
        } finally {
            source.producer.set(A);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"success", "failure", "request"})
    void evenLateAliasedValuesRemainOwnedByTheApplication(String outcome) throws Exception {
        AtomicInteger closes = new AtomicInteger();
        AutoCloseable resource = closes::incrementAndGet;
        Source late = new Source();
        late.refuse = true;
        SettableFuture<Object> request = SettableFuture.create();
        SettableFuture<Object> deciding = SettableFuture.create();
        try (TaskGroup<Void> group = runtime.groupDraft("resources", LIMIT)
                .closeGrace(Duration.ZERO)
                .cancelOn(request)
                .adopt(A, Futures.immediateFuture(resource))
                .adopt(B, late)
                .adopt(C, deciding)
                .submitAll()) {
            if (outcome.equals("success")) {
                assertTrue(late.producer.set(resource));
                assertTrue(deciding.set(resource));
            } else if (outcome.equals("request")) {
                assertTrue(request.set(C));
            } else {
                assertTrue(deciding.setException(new IOException("sibling")));
            }
            assertTrue(group.convergenceFuture().isDone());
            TaskGroupResult<Void> result = group.finish();
            assertSame(resource, result.resultOf(A).valueOrThrow());
            if (outcome.equals("success")) {
                assertSame(resource, result.resultOf(B).valueOrThrow());
            } else {
                assertEquals(Map.of("b", 1), result.unexitedExecutions());
                assertTrue(late.producer.set(resource));
                assertFalse(result.resultOf(B).successful());
            }
            runtime.close();
            assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(2)));
            assertEquals(0, closes.get());
        } finally {
            late.producer.set(resource);
            resource.close();
        }
        assertEquals(1, closes.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"wrapped", "absent", "cancelled"})
    void interruptedReadRetriesWithoutChangingTheSelectedFailure(String detail) {
        checkInterruptedRead(detail, false);
        checkInterruptedRead(detail, true);
    }

    private void checkInterruptedRead(String detail, boolean incoming) {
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
        assertTrue(source.producer.set(A));
        try {
            if (incoming) {
                Thread.currentThread().interrupt();
            }
            TaskGroupResult<Object> result = runtime.group("read", LIMIT)
                    .adopt(A, source)
                    .combine(B, par, values -> B)
                    .runAll();
            assertEquals(2, readFlags.size());
            assertEquals(List.of(incoming, false), readFlags, "restore interruption only after the foreign read");
            assertTrue(Thread.currentThread().isInterrupted());
            if (detail.equals("cancelled")) {
                assertEquals(
                        CancellationReason.Kind.CANCELLED_BY_CALLER,
                        verifyNotNull(result.resultOf(A).cancellationReason()).kind());
                assertThrows(CancellationException.class, result::terminalValueOrThrow);
            } else {
                Throwable expected = detail.equals("absent") ? wrapper : cause;
                assertSame(expected, result.resultOf(A).throwable());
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

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aNestedUnfinishedSourceOutlivesOnlyItsOwnGroupExit(boolean reverse) throws Exception {
        Source first = new Source();
        Source second = new Source();
        first.refuse = true;
        second.refuse = true;
        TaskKey<TaskGroupResult<Void>> child = TaskKey.named("child");
        try {
            TaskGroupResult<Void> outer = runtime.group("outer", LIMIT)
                    .par(
                            child,
                            par,
                            () -> runtime.groupInheriting("inner")
                                    .closeGrace(Duration.ZERO)
                                    .cancelOn(Futures.immediateVoidFuture())
                                    .adopt(A, first)
                                    .adopt(B, second)
                                    .runAll())
                    .runAll()
                    .orThrow();
            assertTrue(outer.executionExitConfirmed());
            assertTrue(outer.unexitedExecutions().isEmpty());
            TaskGroupResult<Void> nested = verifyNotNull(outer.valuesOrThrow().valueOf(child));
            assertFalse(nested.executionExitConfirmed());
            assertEquals(Map.of("a", 1, "b", 1), nested.unexitedExecutions());
            assertTrue(nested.members().isEmpty());
            runtime.close();
            for (Source source : reverse ? List.of(second, first) : List.of(first, second)) {
                assertFalse(runtime.awaitQuiescence(Duration.ZERO));
                assertEquals(List.of(true), source.cancellations);
                assertTrue(source.producer.set(A));
            }
            assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(2)));
            assertEquals(Map.of("a", 1, "b", 1), nested.unexitedExecutions());
            assertTrue(nested.members().isEmpty());
            assertTrue(outer.executionExitConfirmed());
        } finally {
            first.producer.set(A);
            second.producer.set(B);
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
        ScopeLocal<Object> grant = ScopeLocal.named("grant");
        Object expected = shadow ? B : A;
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
                return inline;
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
                .register(DIRECT, worker)
                .register(broken, rejecting)
                .build()) {
            Future<?> outcome = caller.submit(() -> {
                GroupStart start = scoped.group("partial", LIMIT)
                        .binding(grant, A)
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
                        return A;
                    } catch (Throwable failure) {
                        cleanup.completeExceptionally(failure);
                        throw failure;
                    }
                };
                GroupStep step = shadow
                        ? start.par(
                                A,
                                scoped.par(DIRECT),
                                TaskOptions.inheritTimeout().binding(grant, B),
                                body)
                        : start.par(A, scoped.par(DIRECT), body);
                return step.par(B, scoped.par(broken), () -> B).adopt(C, tail).runAll();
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
