package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_CALLER;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.DEADLINE_EXCEEDED;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.collect.Collections2;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Lists;
import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Properties of {@code design/batch-settle-attribution.md}. */
class BatchSettlementPropertyTest {
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anExternalStopOnlyReclassifiesUnfinishedPositions(boolean deadline) throws Exception {
        try (BatchQueueFixture fixture = new BatchQueueFixture()) {
            for (int prefix = 0; prefix <= 3; prefix++) {
                for (int failed = -1; failed < prefix; failed++) {
                    String input = "prefix=" + prefix + ", failed=" + failed;
                    fixture.queue.reset();
                    SettableFuture<Void> stop = SettableFuture.create();
                    int bad = failed;
                    IllegalStateException problem = new IllegalStateException();
                    TaskBatch<Integer> batch = fixture.par.submitBatch(
                            BatchQueueFixture.INPUT,
                            i -> {
                                if (i == bad) {
                                    throw problem;
                                }
                                return i;
                            },
                            BatchQueueFixture.OPTIONS
                                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                                    .parallelism(2)
                                    .cancelOn(stop));
                    for (int i = 0; i < prefix; i++) {
                        fixture.queue.accepted.get(i).run();
                    }
                    if (deadline) {
                        fixture.clock.advance(BatchQueueFixture.LIMIT);
                    } else {
                        stop.set(null);
                    }
                    fixture.queue.accepted.forEach(Runnable::run);
                    assertTrue(batch.awaitExecutionExit(Duration.ZERO), input);
                    TaskBatchResult<Integer> frozen = batch.finish();
                    TaskBatchResult<Integer> withoutToken = new TaskBatchResult<>(
                            "window", frozen.results(), frozen.completions(), frozen.unexitedExecutions());
                    if (bad >= 0) {
                        assertSame(problem, frozen.termination().failure(), input);
                        assertSame(problem, withoutToken.termination().failure(), input);
                    } else {
                        TerminationAssertions.assertScopeCancelled(
                                frozen.termination(), deadline ? DEADLINE_EXCEEDED : CANCELLED_BY_CALLER);
                        assertEquals(
                                "window",
                                verifyNotNull(frozen.termination().cancellationReason())
                                        .source(),
                                input);
                        TerminationAssertions.assertScopeCancelled(
                                withoutToken.termination(), deadline ? DEADLINE_EXCEEDED : CANCELLED_BY_PARENT_SCOPE);
                    }
                    for (int i = 0; i < BatchQueueFixture.INPUT.size(); i++) {
                        ImmediateResult<Integer> item = frozen.results().get(i);
                        if (i >= prefix) {
                            TerminationAssertions.assertCancelled(
                                    item.termination(), deadline ? DEADLINE_EXCEEDED : CANCELLED_BY_PARENT_SCOPE);
                        } else if (i == bad) {
                            assertSame(problem, item.throwable(), input);
                        } else {
                            assertEquals(i, item.termination().value(), input);
                        }
                    }
                }
            }
        }
    }

    @Test
    void onlyTheFirstFailureCanContributeToTheOneLineReport() {
        for (String separator : Arrays.asList("\r\n", "\n", "\u2028", "\u2029", null)) {
            MessageProbe first = new MessageProbe(separator);
            MessageProbe second = new MessageProbe("unused");
            List<ImmediateResult<Integer>> items = new ArrayList<>();
            items.add(ImmediateResult.cancelled(CancellationReason.deadlineExceeded(), new CancellationException()));
            assertFalse(report(items).contains("firstException"));
            items.add(ImmediateResult.failed(FailureCause.userCodeFailure(first)));
            items.add(ImmediateResult.failed(FailureCause.userCodeFailure(second)));
            String text = report(items);
            assertTrue(text.contains(separator == null ? MessageProbe.class.getName() : "left right"), text);
            assertFalse(text.matches("(?s).*\\R.*"), text);
            assertEquals(1, first.calls, text);
            assertEquals(0, second.calls, text);
        }
    }

    private static String report(List<ImmediateResult<Integer>> items) {
        return new TaskBatchResult<>("batch", items, Collections.nCopies(items.size(), null), Collections.emptyMap())
                .reportString();
    }

    private static final class MessageProbe extends RuntimeException {
        private final String separator;
        private int calls;

        MessageProbe(String separator) {
            this.separator = separator;
        }

        @Override
        public String getMessage() {
            calls++;
            if (separator == null) {
                throw new IllegalStateException();
            }
            return "left" + separator + "right";
        }
    }

    @Test
    void everyPublishAndListenerOrderHasOneAbsorbingResult() throws Exception {
        for (List<String> order :
                Collections2.permutations(List.of("value", "failure", "cancel", "interrupt", "listen"))) {
            for (Object value : Arrays.asList(null, new Object(), new Exception())) {
                SettlementPromise future = new SettlementPromise();
                CancellationException failure = new CancellationException();
                AtomicInteger initialCalls = new AtomicInteger();
                AtomicInteger addedCalls = new AtomicInteger();
                future.addListener(initialCalls::incrementAndGet, Runnable::run);
                boolean registered = false;
                String winner = null;
                for (String action : order) {
                    String input = order + " at " + action + " value=" + value;
                    if (action.equals("listen")) {
                        registered = true;
                        future.addListener(addedCalls::incrementAndGet, Runnable::run);
                    } else {
                        boolean accepted = action.equals("value")
                                ? future.set(value)
                                : action.equals("failure")
                                        ? future.setException(failure)
                                        : future.cancel(action.equals("interrupt"));
                        assertEquals(winner == null, accepted, input);
                        if (winner == null) winner = action;
                    }
                    assertEquals(winner != null, future.isDone(), input);
                    assertEquals(winner == null ? 0 : 1, initialCalls.get(), input + " initial listener");
                    assertEquals(winner != null && registered ? 1 : 0, addedCalls.get(), input + " added listener");
                    assertEquals("interrupt".equals(winner), future.wasInterrupted(), input);
                    boolean cancelled = "interrupt".equals(winner) || "cancel".equals(winner);
                    assertEquals(cancelled, future.isCancelled(), input);
                    if (cancelled) assertThrows(CancellationException.class, () -> Futures.getDone(future), input);
                    else if ("value".equals(winner)) assertSame(value, Futures.getDone(future), input);
                    else if ("failure".equals(winner))
                        assertSame(
                                failure,
                                assertThrows(ExecutionException.class, () -> Futures.getDone(future), input)
                                        .getCause(),
                                input);
                }
            }
        }
    }

    @Test
    void freezingPinnedOutcomesDoesNotRereadTheDelegate() throws Exception {
        for (String cancelAt : List.of("never", "before", "after")) {
            for (String kind : List.of("value", "null", "throwable", "failure", "rejection")) {
                SettableFuture<Object> raw = SettableFuture.create();
                AtomicInteger reads = new AtomicInteger();
                ListenableFuture<Object> counted = new SimpleForwardingListenableFuture<Object>(raw) {
                    @Override
                    public @Nullable Object get() throws InterruptedException, ExecutionException {
                        reads.incrementAndGet();
                        return super.get();
                    }

                    @Override
                    public @Nullable Object get(long timeout, TimeUnit unit)
                            throws InterruptedException, ExecutionException, TimeoutException {
                        reads.incrementAndGet();
                        return super.get(timeout, unit);
                    }
                };
                Object value = kind.equals("null") ? null : kind.equals("throwable") ? new Exception() : new Object();
                Throwable failure = kind.equals("rejection")
                        ? new SubmissionException(new Exception())
                        : kind.equals("failure") ? new Exception() : null;
                CancellationToken token = CancellationToken.create();
                Task<Object> task = Task.of("task", token, counted);
                if (failure == null) raw.set(value);
                else raw.setException(failure);
                TaskTermination<Object> pin = verifyNotNull(Futures.getDone(task.terminationFuture()));
                int baseline = reads.get();
                assertTrue(baseline > 0, kind);
                if (cancelAt.equals("before")) token.cancel();
                ImmediateResult<Object> frozen = ImmediateResult.fromTask(task, pin);
                if (cancelAt.equals("after")) token.cancel();
                assertSame(pin, frozen.termination(), kind);
                assertSame(pin, task.termination(), kind);
                TaskExitObservation<Object> exit = verifyNotNull(Futures.getDone(task.completionFuture()));
                assertEquals(failure == null, frozen.successful(), kind);
                if (failure == null) {
                    assertSame(value, exit.result(), kind);
                    assertSame(value, Futures.getDone(frozen.asFuture()), kind);
                } else {
                    assertEquals(
                            kind.equals("rejection"),
                            verifyNotNull(frozen.failureCause()).submissionRejected(),
                            kind);
                    assertSame(failure, exit.failure(), kind);
                    assertSame(
                            failure,
                            assertThrows(ExecutionException.class, () -> Futures.getDone(frozen.asFuture()), kind)
                                    .getCause(),
                            kind);
                }
                assertEquals(baseline, reads.get(), kind + " cancelAt=" + cancelAt);
            }
        }
    }

    @Test
    void failureReadsUseFreshWrappersWithoutCallingTheFailure() {
        AtomicInteger calls = new AtomicInteger();
        List<Throwable> failures = List.of(
                new Exception("private-message") {
                    @Override
                    public String getMessage() {
                        throw touched(calls);
                    }

                    @Override
                    public String toString() {
                        throw touched(calls);
                    }
                },
                new CancellationException("private-message") {
                    @Override
                    public String getMessage() {
                        throw touched(calls);
                    }

                    @Override
                    public String toString() {
                        throw touched(calls);
                    }
                },
                new Error("private-message") {
                    @Override
                    public String getMessage() {
                        throw touched(calls);
                    }

                    @Override
                    public String toString() {
                        throw touched(calls);
                    }
                });
        for (Throwable failure : failures) {
            String input = failure.getClass().getName();
            TaskExecutionContext context = PreparedStates.singleTaskContext("opaque");
            ExecutionPhaseHintFuture<Object> command = TaskSubmissions.prepare(context, () -> {
                PreparedStates.throwUnchecked(failure);
                return null;
            });
            Task<Object> task = Task.of("opaque", context.multiTaskContext().cancellationToken(), command);
            command.run();
            assertTrue(command.isDone(), input);
            Set<ExecutionException> wrappers = Collections.newSetFromMap(new IdentityHashMap<>());
            for (int i = 0; i < 3; i++) {
                ExecutionException plain = assertThrows(ExecutionException.class, command::get, input);
                ExecutionException timed =
                        assertThrows(ExecutionException.class, () -> command.get(0, TimeUnit.NANOSECONDS), input);
                assertTrue(wrappers.add(plain), input);
                assertTrue(wrappers.add(timed), input);
                assertSame(failure, plain.getCause(), input);
                assertSame(failure, timed.getCause(), input);
            }
            assertSame(failure, FailurePreservingFuture.settledResult(command).throwable(), input);
            ImmediateResult<Object> frozen = ImmediateResult.fromTask(task);
            for (Object rendered : List.of(
                    task,
                    command,
                    frozen,
                    frozen.termination(),
                    frozen.asFuture(),
                    verifyNotNull(frozen.failureCause()))) {
                assertFalse(rendered.toString().contains("private-message"), input);
            }
            assertEquals(0, calls.get(), input);
        }
    }

    private static AssertionError touched(AtomicInteger calls) {
        calls.incrementAndGet();
        return new AssertionError("user object rendered");
    }

    @Test
    void diagnosticsUseIdentityWithoutDispatchingToTheValue() {
        AtomicInteger calls = new AtomicInteger();
        Object hostile = new Object() {
            @Override
            public String toString() {
                throw touched(calls);
            }

            @Override
            public int hashCode() {
                throw touched(calls);
            }
        };
        for (String kind : List.of("anonymous", "self", "null")) {
            SettlementPromise source = new SettlementPromise();
            Task<Object> task = Task.of("opaque", CancellationToken.create(), source);
            Object value = kind.equals("self") ? task : kind.equals("null") ? null : hostile;
            source.set(value);
            ImmediateResult<Object> frozen = ImmediateResult.fromTask(task);
            String identity = value == null ? "null" : "@" + Integer.toHexString(System.identityHashCode(value));
            for (Object rendered : List.of(source, task, frozen, frozen.termination(), frozen.asFuture())) {
                String marker = kind.equals("self") && rendered instanceof Task ? "this future" : identity;
                assertTrue(rendered.toString().contains(marker), kind + " owner=" + rendered.getClass());
            }
            assertEquals(0, calls.get(), kind);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "value", "runtime", "error", "interrupt"})
    void diagnosticDetailReadsOnceAndCannotLoseInterruption(String effect) {
        for (boolean incoming : List.of(true, false)) {
            for (String flag : List.of("clear", "preserve", "set")) {
                String input = "incoming=" + incoming + " flag=" + flag;
                AtomicInteger calls = new AtomicInteger();
                Object value = new Object();
                Object fallback = new Object();
                try {
                    if (incoming) Thread.currentThread().interrupt();
                    Object result = ResultObjects.readFailureDetail(
                            () -> {
                                calls.incrementAndGet();
                                if (flag.equals("clear")) Thread.interrupted();
                                if (flag.equals("set")) Thread.currentThread().interrupt();
                                if (effect.equals("runtime")) throw new IllegalStateException();
                                if (effect.equals("error")) throw new AssertionError();
                                if (effect.equals("interrupt"))
                                    PreparedStates.throwUnchecked(new InterruptedException());
                                return effect.equals("null") ? null : value;
                            },
                            fallback);
                    assertSame(effect.equals("null") ? null : effect.equals("value") ? value : fallback, result, input);
                    assertEquals(1, calls.get(), input);
                    assertEquals(
                            incoming || flag.equals("set") || effect.equals("interrupt"),
                            Thread.currentThread().isInterrupted(),
                            input);
                } finally {
                    Thread.interrupted();
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUCCESS", "CANCELLED", "FAILURE"})
    void onlyTheDiagnosticReaderDegradesAnUnreadableDelegateToUnknown(String event) {
        SettableFuture<Object> settled = SettableFuture.create();
        Object value = new Object();
        Exception failure = new Exception("private-message");
        if (event.equals("CANCELLED")) settled.cancel(false);
        else if (event.equals("FAILURE")) settled.setException(failure);
        else settled.set(value);
        for (Throwable fault : Arrays.asList(
                null, new IllegalStateException("private-message"), new AssertionError("private-message"))) {
            ListenableFuture<Object> external = new SimpleForwardingListenableFuture<Object>(settled) {
                @Override
                public @Nullable Object get() throws InterruptedException, ExecutionException {
                    if (fault != null) PreparedStates.throwUnchecked(fault);
                    return super.get();
                }
            };
            String branch = ResultObjects.doneBranch(external, new Object());
            String input = fault == null ? "readable" : fault.getClass().getName();
            if (fault == null) assertTrue(branch.startsWith(event), input);
            else {
                assertTrue(branch.startsWith("UNKNOWN"), input);
                assertTrue(branch.contains(fault.getClass().getName()), input);
            }
            CancellationToken token = CancellationToken.create();
            if (event.equals("CANCELLED")) {
                // A cancelled task needs no payload read, even when get() would throw.
                TerminationAssertions.assertCancelled(
                        Task.settleTermination("task", token, external), CancellationReason.Kind.CANCELLED_BY_CALLER);
            } else if (fault != null) {
                assertSame(
                        fault,
                        assertThrows(Throwable.class, () -> Task.settleTermination("task", token, external), input),
                        input);
            } else {
                TaskTermination<Object> outcome = Task.settleTermination("task", token, external);
                if (event.equals("FAILURE")) {
                    TerminationAssertions.assertUserFailure(outcome);
                    assertSame(
                            failure,
                            java.util.Objects.requireNonNull(outcome.failureCause())
                                    .cause(),
                            input);
                } else {
                    assertTrue(outcome.successful(), input);
                    assertSame(value, outcome.value(), input);
                }
            }
            assertFalse(branch.contains("private-message"), input);
            assertTrue(ResultObjects.doneBranch(settled, new Object()).startsWith(event), input);
        }
    }

    private static final ImmutableList<Integer> INDICES = ImmutableList.of(0, 1, 2);

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @Test
    void everyReportRetainsOnlyThePositionsSettledAtItsRead() {
        List<Exception> errors = ImmutableList.of(new Exception(), new Exception(), new Exception());
        for (List<TaskTermination.Kind> word :
                Lists.cartesianProduct(Collections.nCopies(3, ImmutableList.copyOf(TaskTermination.Kind.values())))) {
            for (List<Integer> order : Collections2.permutations(INDICES)) {
                List<SettableFuture<Integer>> tasks =
                        ImmutableList.of(SettableFuture.create(), SettableFuture.create(), SettableFuture.create());
                TaskBatch<Integer> batch = PreparedStates.batchOver(CancellationToken.create(), tasks);
                List<TaskBatch.BatchReport> reports = new ArrayList<>();
                reports.add(batch.report());
                for (int i : order) {
                    switch (word.get(i)) {
                        case SUCCESS:
                            tasks.get(i).set(i);
                            break;
                        case FAILED:
                            tasks.get(i).setException(errors.get(i));
                            break;
                        case CANCELLED:
                            tasks.get(i).cancel(true);
                            break;
                    }
                    reports.add(batch.report());
                }
                for (int count = 0; count <= order.size(); count++) {
                    List<Integer> prefix = order.subList(0, count);
                    String input = "word=" + word + ", prefix=" + prefix;
                    Map<TaskTermination.Kind, Integer> expected = new EnumMap<>(TaskTermination.Kind.class);
                    Throwable first = null;
                    for (int i : INDICES) {
                        if (prefix.contains(i)) {
                            expected.merge(word.get(i), 1, Integer::sum);
                            if (word.get(i) == TaskTermination.Kind.FAILED && first == null) {
                                first = errors.get(i);
                            }
                        }
                    }
                    TaskBatch.BatchReport report = reports.get(count);
                    assertEquals(expected, report.terminationCounts(), input);
                    assertEquals(order.size() - count, report.pending(), input);
                    assertSame(first, report.firstException(), input);
                }
            }
        }
    }

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aBrokenPublishedSnapshotCannotBeMistakenForMissingData(boolean terminal) {
        IllegalStateException failure = new IllegalStateException("snapshot failed");
        CancellationToken token = CancellationToken.create();
        SettableFuture<Integer> value = SettableFuture.create();
        TaskObservation<Integer> observation = TaskObservation.of(
                () -> {
                    throw failure;
                },
                value);
        Task<Integer> broken = Task.of("broken", token, value, observation);
        Task<Integer> ready = Task.of("ready", token, Futures.immediateFuture(1));
        TaskBatch<Integer> batch = TaskBatch.of(
                ExecutionExitTracker.empty(),
                Futures.immediateVoidFuture(),
                Collections.singletonList(terminal ? ready : broken),
                token,
                Duration.ZERO);
        value.set(1);
        assertTrue(broken.terminationFuture().isDone());
        assertTrue(broken.completionFuture().isDone());
        AssertionError error =
                assertThrows(AssertionError.class, () -> batch.finishCombined(terminal ? broken : ready));
        assertSame(failure, com.google.common.base.Throwables.getRootCause(error));
    }
}
