package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

import com.google.common.util.concurrent.AbstractFuture;
import com.google.common.util.concurrent.MoreExecutors;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Delayed;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RunnableScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class GroupDraftPropertyTest {
    private static final Duration LIMIT = Duration.ofSeconds(10);
    private static final ParId POOL = ParId.of("worker");
    private static final TaskKey<Object> A = TaskKey.named("Aa");
    private static final TaskKey<Object> B = TaskKey.named("BB");
    private static final TaskKey<Object> C = TaskKey.named(" c ");
    private static final TaskKey<Object> END = TaskKey.named("end");
    private static final ScopeLocal<Object> INPUT = ScopeLocal.named("input");
    private final ManualClock clock = new ManualClock();
    private final ExecutorService inline = MoreExecutors.newDirectExecutorService();
    private final ParRuntime runtime = ParRuntime.builder()
            .ticker(clock.ticker())
            .timeoutScheduler(clock.scheduler())
            .register(POOL, inline)
            .build();
    private final Par par = runtime.par(POOL);

    @AfterEach
    void shutDown() {
        runtime.close();
        inline.shutdownNow();
    }

    private static class Source extends AbstractFuture<Object> {
        int listeners;
        boolean refuse;
        final List<Boolean> cancellations = new ArrayList<>();

        @Override
        public void addListener(Runnable action, Executor executor) {
            listeners++;
            super.addListener(action, executor);
        }

        @Override
        public boolean cancel(boolean interrupt) {
            cancellations.add(interrupt);
            return !refuse && super.cancel(interrupt);
        }

        void succeed(Object value) {
            assertTrue(set(value));
        }

        void fail(Throwable cause) {
            assertTrue(setException(cause));
        }

        @Override
        public boolean equals(Object other) {
            throw new AssertionError("source compared");
        }

        @Override
        public int hashCode() {
            throw new AssertionError("source hashed");
        }
    }

    private static Source pendingUntilObserved(Object value) {
        // Rejected calls must leave a pending source untouched. If a broken stage guard admits
        // the call, complete it at registration so the test can report the unexpected subscription
        // instead of waiting for its own thread to settle the source with the manual clock stopped.
        return new Source() {
            @Override
            public void addListener(Runnable action, Executor executor) {
                if (!isDone()) succeed(value);
                super.addListener(action, executor);
            }
        };
    }

    enum Admission {
        SUCCESS,
        CLOSED,
        NO_PARENT
    }

    @ParameterizedTest
    @EnumSource(Admission.class)
    @SuppressWarnings("NullAway")
    void onlyTheCurrentStageCanTransferOwnershipEvenWhenAdmissionFails(Admission admission) throws Exception {
        ExecutorService other = Executors.newSingleThreadExecutor();
        Source first = pendingUntilObserved(A);
        Source last = pendingUntilObserved(C);
        AtomicInteger calls = new AtomicInteger();
        GroupStart start =
                admission == Admission.NO_PARENT ? runtime.groupInheriting("draft") : runtime.group("draft", LIMIT);
        try (ParRuntime foreign = ParRuntime.builder().register(POOL, inline).build()) {
            Par wrong = foreign.par(POOL);
            assertSame(start, start.closeGrace(Duration.ZERO));
            assertRejectedOffThread(other, () -> start.adopt(null, first), start::runAll);
            assertThrows(IllegalArgumentException.class, () -> start.adopt(A, wrong, first));
            GroupStep one = start.adopt(A, first);
            assertThrows(IllegalStateException.class, () -> start.par(null, null, null));
            assertThrows(IllegalStateException.class, start::runAll);
            assertRejectedOffThread(other, () -> one.par(null, null, null), one::runAll);
            assertThrows(IllegalArgumentException.class, () -> one.adopt(B, par, first));
            assertThrows(IllegalArgumentException.class, () -> one.adopt(TaskKey.named(A.name()), last));
            assertThrows(IllegalArgumentException.class, () -> one.combine(A, par, values -> null));
            assertThrows(IllegalArgumentException.class, () -> one.par(B, wrong, calls::incrementAndGet));
            assertThrows(NullPointerException.class, () -> one.par(B, par, null));
            GroupStep two = one.par(B, par, calls::incrementAndGet);
            assertThrows(IllegalStateException.class, () -> one.adopt(null, last));
            assertThrows(IllegalStateException.class, one::runAll);
            assertThrows(IllegalArgumentException.class, () -> two.adopt(B, par, last));
            GroupStep three = two.adopt(C, par, last);
            assertThrows(IllegalArgumentException.class, () -> three.combineValues(END, wrong, values -> null));
            CombinedGroupStep<Object> combined = three.combine(END, par, values -> calls.incrementAndGet());
            assertRejectedOffThread(other, combined::runAll);
            for (Executable stale : List.<Executable>of(start::runAll, one::runAll, two::runAll, three::runAll)) {
                assertThrows(IllegalStateException.class, stale);
            }
            assertEquals(0, calls.get());
            for (Source source : List.of(first, last)) {
                assertEquals(0, source.listeners);
                assertTrue(source.cancellations.isEmpty());
                assertFalse(source.isDone());
            }
            if (admission == Admission.SUCCESS) {
                first.succeed(A);
                last.succeed(C);
                TaskGroupResult<Object> result = combined.runAll().orThrow();
                assertEquals(
                        List.of(A.name(), B.name(), C.name()),
                        result.results().keySet().asList());
                assertSame(A, result.valuesOrThrow().valueOf(A));
                assertEquals(1, result.valuesOrThrow().valueOf(B));
                assertSame(C, result.valuesOrThrow().valueOf(C));
                assertEquals(2, result.terminalValueOrThrow());
            } else if (admission == Admission.CLOSED) {
                runtime.close();
                assertThrows(IllegalStateException.class, combined::runAll);
            } else {
                assertThrows(IllegalArgumentException.class, combined::runAll);
            }
            assertThrows(IllegalStateException.class, combined::runAll);
            assertEquals(admission == Admission.SUCCESS ? 2 : 0, calls.get());
            for (Source source : List.of(first, last)) {
                assertEquals(admission == Admission.SUCCESS ? 1 : 0, source.listeners);
                assertEquals(admission == Admission.SUCCESS ? List.of() : List.of(true), source.cancellations);
            }
        } finally {
            other.shutdownNow();
        }
    }

    private static void assertRejectedOffThread(ExecutorService other, Executable... rejected) throws Exception {
        other.submit(() -> {
                    for (Executable action : rejected) {
                        assertThrows(IllegalStateException.class, action);
                    }
                })
                .get(2, TimeUnit.SECONDS);
    }

    @Test
    @SuppressWarnings("NullAway")
    void namesRetainSpacesAndOnlyTheOriginalKeyCanAddressItsValue() {
        assertThrows(NullPointerException.class, () -> TaskKey.named(null));
        List<String> spaces = List.of("", " ", "\t\n", " \r\n ");
        for (String left : spaces) {
            for (String right : spaces) {
                assertThrows(IllegalArgumentException.class, () -> TaskKey.named(left + right));
                for (String stem : List.of("Aa", "BB", "customer", "顾客")) {
                    String name = left + stem + right;
                    TaskKey<String> key = TaskKey.named(name);
                    TaskKey<Integer> fresh = TaskKey.named(name);
                    assertEquals(name, key.name());
                    assertEquals(name, key.toString());
                    assertNotEquals(key, fresh);
                    TaskGroupResult<Void> result = runtime.group("names", LIMIT)
                            .par(key, par, () -> name)
                            .runAll();
                    assertSame(name, result.valuesOrThrow().valueOf(key));
                    assertThrows(IllegalArgumentException.class, () -> result.resultOf(fresh));
                    assertThrows(
                            IllegalArgumentException.class,
                            () -> result.valuesOrThrow().valueOf(fresh));
                }
            }
        }
    }

    private static final class Scheduled extends Source implements RunnableScheduledFuture<Object> {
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

    @ParameterizedTest
    @ValueSource(strings = {"append", "combine", "submit", "retry"})
    void periodicityIsCheckedOnlyAfterValidationAndCannotReviveAnOldStage(String action) {
        Scheduled source = new Scheduled();
        GroupStart start = runtime.group("scheduled", LIMIT);
        GroupStep step = start.par(A, par, () -> A);
        assertThrows(IllegalStateException.class, () -> start.adopt(B, source));
        assertThrows(IllegalArgumentException.class, () -> step.adopt(A, par, source));
        assertEquals(0, source.checks);
        assertThrows(UnsupportedOperationException.class, () -> step.adopt(B, source));
        assertEquals(1, source.checks);
        assertEquals(0, source.listeners);
        assertTrue(source.cancellations.isEmpty());
        AtomicReference<Supplier<TaskGroupResult<?>>> submission = new AtomicReference<>();
        source.query = () -> {
            switch (action) {
                case "append":
                    submission.set(step.par(B, par, () -> B)::runAll);
                    break;
                case "combine":
                    submission.set(step.combine(B, par, values -> B)::runAll);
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
            source.succeed(B);
            submission.set(step.adopt(B, par, source)::runAll);
        } else {
            assertThrows(IllegalStateException.class, () -> step.adopt(B, par, source));
            assertFalse(source.isDone());
        }
        TaskGroupResult<?> result = verifyNotNull(submission.get()).get();
        assertEquals(2, source.checks);
        assertEquals(action.equals("retry") ? 1 : 0, source.listeners);
        assertTrue(source.cancellations.isEmpty());
        assertSame(A, result.orThrow().valuesOrThrow().valueOf(A));
        if (!action.equals("submit")) {
            assertSame(B, result.resultOf(B).termination().value());
        }
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    @SuppressWarnings("NullAway")
    void rejectedSettingsLeaveBindingsPolicyAndSignalOnTheCurrentStart(JoinPolicy policy) {
        for (boolean empty : new boolean[] {false, true}) {
            for (int signal = 0; signal < 4; signal++) {
                Source request = new Source();
                Source source = new Source();
                GroupDraft.Start start = runtime.groupDraft("request", LIMIT);
                assertSame(start, start.binding(INPUT, B));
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
                    request.succeed(A);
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
                    GroupDraft.Step step = start.adopt(A, source).par(B, par, () -> {
                        entered.incrementAndGet();
                        return INPUT.get();
                    });
                    GroupDraft.Combined<Object> complete = step.combine(END, par, values -> entered.incrementAndGet());
                    assertEquals(0, request.listeners);
                    assertEquals(0, source.listeners);
                    if (signal == 0) {
                        source.fail(new IllegalArgumentException("business"));
                    }
                    TaskGroupResult<Object> result;
                    try (TaskGroup<Object> group = complete.submitAll()) {
                        // All handoffs are inline. Waiting here would hang on a lost request with the clock stopped.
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
                        for (TaskKey<Object> key : List.of(A, B, END)) {
                            assertEquals(
                                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                                    verifyNotNull(result.resultOf(key).cancellationReason())
                                            .kind());
                        }
                    } else {
                        assertEquals(policy == JoinPolicy.AWAIT_ALL ? 1 : 0, entered.get());
                        if (policy == JoinPolicy.AWAIT_ALL) {
                            assertSame(B, result.resultOf(B).termination().value());
                        }
                    }
                }
                assertEquals(0, clock.pendingHandles());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    void preparationRollbackOnlyWaitsForTheAttachedPrefix(int prefix) throws Exception {
        List<Source> sources = List.of(new Source(), new Source(), new Source());
        sources.forEach(source -> source.refuse = true);
        AtomicInteger entered = new AtomicInteger();
        Par broken = spy(par);
        IllegalStateException failure = new IllegalStateException("preparation failed");
        doThrow(failure).when(broken).executorRuntime();
        GroupStep step = runtime.group("rollback", LIMIT).par(A, prefix == 0 ? broken : par, entered::incrementAndGet);
        for (int i = 0; i < sources.size(); i++) {
            step = step.adopt(TaskKey.named("source" + i), sources.get(i))
                    .par(TaskKey.named("body" + i), prefix == i + 1 ? broken : par, entered::incrementAndGet);
        }
        CombinedGroupStep<Object> combined = step.combine(END, par, values -> entered.incrementAndGet());
        try {
            assertSame(failure, assertThrows(IllegalStateException.class, combined::runAll));
            assertEquals(0, entered.get());
            runtime.close();
            for (int i = 0; i < sources.size(); i++) {
                Source source = sources.get(i);
                assertEquals(List.of(true), source.cancellations);
                assertEquals(i < prefix ? 1 : 0, source.listeners);
                if (i < prefix) {
                    assertFalse(runtime.awaitQuiescence(Duration.ZERO));
                    source.succeed(i);
                } else {
                    assertFalse(source.isDone());
                }
            }
            assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(2)));
        } finally {
            for (Source source : sources) {
                if (!source.isDone()) {
                    source.succeed(A);
                }
            }
        }
    }
}
