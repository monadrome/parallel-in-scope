package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.junit.jupiter.api.Assertions.*;

import com.google.common.collect.Collections2;
import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Checks transport, aggregate signals and diagnostics independently of task classification. */
class FutureSettlementPropertyTest {
    private static final class Promise extends FailurePreservingFuture<Object> {
        @Override
        protected String pendingToString() {
            return "promise";
        }
    }

    @Test
    void everyPublishAndListenerOrderHasOneAbsorbingResult() throws Exception {
        for (List<String> order :
                Collections2.permutations(List.of("value", "failure", "cancel", "interrupt", "listen"))) {
            for (Object value : Arrays.asList(null, new Object(), new Exception())) {
                Promise future = new Promise();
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

    @ParameterizedTest
    @ValueSource(strings = {"success", "failure", "cancelTask", "cancelSignal"})
    void independentSignalsCommunicateNoPayloadAndOnlyPendingCancellationReachesWork(String event) throws Exception {
        List<Object> values = event.equals("success")
                ? Arrays.asList(null, new Object(), new Exception())
                : Collections.singletonList(null);
        for (Object value : values) {
            for (boolean interrupt : List.of(true, false)) {
                Promise work = new Promise();
                Exception failure = new Exception();
                ListenableFuture<?> first = work.outcomeSignal();
                ListenableFuture<?> second = work.outcomeSignal();
                assertNotSame(first, second);
                assertFalse(first.isDone());
                assertFalse(second.isDone());
                if (event.equals("success")) {
                    assertTrue(work.set(value));
                    assertSame(value, Futures.getDone(work));
                } else if (event.equals("failure")) work.setException(failure);
                else if (event.equals("cancelTask")) assertTrue(work.cancel(interrupt));
                else assertTrue(first.cancel(interrupt));
                for (ListenableFuture<?> signal : List.of(first, second, work.outcomeSignal())) {
                    assertTrue(signal.isDone());
                    assertFalse(signal.cancel(!interrupt));
                    if (event.equals("success")) assertNull(Futures.getDone(signal), "value=" + value);
                    else assertTrue(signal.isCancelled());
                }
                boolean cancelled = event.startsWith("cancel");
                assertEquals(cancelled, work.isCancelled());
                assertEquals(cancelled && interrupt, work.wasInterrupted());
                if (event.equals("failure"))
                    assertSame(
                            failure,
                            assertThrows(ExecutionException.class, () -> Futures.getDone(work))
                                    .getCause());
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
            Promise source = new Promise();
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
        if (event.equals("CANCELLED")) settled.cancel(false);
        else if (event.equals("FAILURE")) settled.setException(new Exception("private-message"));
        else settled.set(new Object());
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
                assertSame(fault, assertThrows(Throwable.class, external::get, input), input);
            }
            assertFalse(branch.contains("private-message"), input);
            assertTrue(ResultObjects.doneBranch(settled, new Object()).startsWith(event), input);
        }
    }
}
