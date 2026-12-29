package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.junit.jupiter.api.Assertions.*;

import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationToken.State;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Compares record actions with a ledger of unclaimed, claimed and retired slots. */
class ExecutionSlotPropertyTest {
    private enum Action {
        CLAIM,
        SKIP,
        CONDITIONAL_SKIP,
        EXIT
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 5, 9})
    void recordSignalsAndSummaryMatchEveryPrefix(int count) {
        for (int seed = 0; seed < 24; seed++) {
            Random random = new Random(seed);
            ExecutionExitTracker tracker = ExecutionExitTracker.create(count);
            List<ExecutionRecord> slots = new ArrayList<>();
            List<String> names = new ArrayList<>();
            Set<Integer> pending = new HashSet<>();
            Set<Integer> claimed = new HashSet<>();
            Set<Integer> exited = new HashSet<>();
            for (int i = 0; i < count; i++) {
                String name = "unit-" + i % 2;
                names.add(name);
                slots.add(tracker.register(PreparedStates.singleTaskScope(name)));
                pending.add(i);
            }
            Map<String, Integer> initial = tracker.unexitedExecutionSummary();
            Map<String, Integer> original = new HashMap<>(initial);
            for (int step = 0; step <= count * 7; step++) {
                Map<String, Integer> expected = new HashMap<>();
                String input = "seed=" + seed + " step=" + step;
                for (int i = 0; i < count; i++) {
                    boolean live = pending.contains(i) || claimed.contains(i);
                    if (live) expected.merge(names.get(i), 1, Integer::sum);
                    ExecutionState state = pending.contains(i)
                            ? ExecutionState.UNCLAIMED
                            : claimed.contains(i)
                                    ? ExecutionState.CLAIMED
                                    : exited.contains(i) ? ExecutionState.EXITED : ExecutionState.SKIPPED;
                    ExecutionRecord record = slots.get(i);
                    assertEquals(state, record.state(), input + " slot=" + i);
                    assertEquals(!live, record.terminal().isDone(), input + " slot=" + i);
                    assertEquals(live, record.isOutstanding(), input + " slot=" + i);
                }
                assertEquals(expected, tracker.unexitedExecutionSummary(), input);
                assertEquals(original, initial, input);
                assertEquals(expected.isEmpty(), tracker.executionExit().isDone(), input);
                if (step == count * 7) break;

                // Finish each remaining slot deterministically after the generated prefix.
                boolean drain = step >= count * 6;
                int index = drain ? step - count * 6 : random.nextInt(count);
                ExecutionRecord record = slots.get(index);
                Action action = drain
                        ? (claimed.contains(index) ? Action.EXIT : Action.SKIP)
                        : Action.values()[random.nextInt(Action.values().length)];
                switch (action) {
                    case CLAIM:
                        boolean won = pending.remove(index);
                        assertEquals(won, record.claim(), input);
                        if (won) claimed.add(index);
                        break;
                    case SKIP:
                        pending.remove(index);
                        record.skipped();
                        break;
                    case CONDITIONAL_SKIP:
                        assertEquals(pending.remove(index), record.skipIfPending(), input);
                        break;
                    case EXIT:
                        if (claimed.remove(index)) exited.add(index);
                        if (exited.contains(index)) record.exited();
                        break;
                    default:
                        throw new AssertionError(action);
                }
            }
            assertTrue(tracker.isDone());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void aThrowingListenerCannotLeakOrDoubleReleaseASlot(int failing) {
        for (Action finish : List.of(Action.SKIP, Action.CONDITIONAL_SKIP, Action.EXIT)) {
            ExecutionExitTracker tracker = ExecutionExitTracker.create(3);
            List<ExecutionRecord> slots = new ArrayList<>();
            for (int i = 0; i < 3; i++) slots.add(tracker.register(PreparedStates.singleTaskScope("slot")));
            AssertionError sentinel = new AssertionError("listener");
            slots.get(failing)
                    .terminal()
                    .addListener(
                            () -> {
                                throw sentinel;
                            },
                            Runnable::run);
            List<Boolean> completions = new ArrayList<>();
            tracker.executionExit()
                    .addListener(
                            () -> completions.add(
                                    slots.stream().allMatch(r -> r.terminal().isDone())),
                            Runnable::run);
            for (int i = 0; i < 3; i++) {
                ExecutionRecord slot = slots.get(i);
                if (finish == Action.EXIT) assertTrue(slot.claim());
                Runnable retire = finish == Action.EXIT
                        ? slot::exited
                        : finish == Action.SKIP ? slot::skipped : slot::skipIfPending;
                String input = finish + " index=" + i;
                if (i == failing) assertSame(sentinel, assertThrows(AssertionError.class, retire::run, input), input);
                else retire.run();
                retire.run();
                assertTrue(slot.terminal().isDone(), input);
                assertEquals(i == 2, tracker.isDone(), input);
                assertEquals(i == 2 ? List.of(true) : List.of(), completions, input);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"empty", "released", "pending"})
    void validationPrecedesSelfWaitAndInterruptionPrecedesCompletion(String lifecycle) throws Exception {
        MultiTaskContext owner = PreparedStates.singleTaskScope("same");
        ExecutionExitTracker tracker = ExecutionExitTracker.create(lifecycle.equals("empty") ? 0 : 1);
        ExecutionRecord slot = lifecycle.equals("empty") ? null : tracker.register(owner);
        boolean done = !lifecycle.equals("pending");
        if (slot != null && done) slot.skipped();
        for (int depth : List.of(-1, 0, 1, 3)) {
            MultiTaskContext current = depth < 0 ? PreparedStates.singleTaskScope("same") : owner;
            for (int d = 0; d < depth; d++) {
                current = MultiTaskContext.resolve(MultiTaskContext.resolution(
                                BatchOptions.inheritTimeout("child").spec(), 1)
                        .structuralParent(current));
            }
            boolean self = depth >= 0 && slot != null;
            TaskExecutionContext previous = TaskExecutionContext.install(new TaskExecutionContext(current, 0, 0));
            try {
                for (boolean interrupted : List.of(true, false)) {
                    for (Duration timeout : Arrays.asList(null, Duration.ofNanos(-1), Duration.ZERO)) {
                        String input = "depth=" + depth + " interrupted=" + interrupted + " timeout=" + timeout;
                        if (interrupted) Thread.currentThread().interrupt();
                        Executable await = () -> tracker.awaitExecutionExit(timeout);
                        if (timeout == null) assertThrows(NullPointerException.class, await, input);
                        else if (timeout.isNegative()) assertThrows(IllegalArgumentException.class, await, input);
                        else if (self) assertThrows(IllegalStateException.class, await, input);
                        else if (interrupted) assertThrows(InterruptedException.class, await, input);
                        else assertEquals(done, tracker.awaitExecutionExit(timeout), input);
                        assertEquals(
                                interrupted && (self || !Duration.ZERO.equals(timeout)), Thread.interrupted(), input);
                        assertEquals(done, tracker.isDone(), input);
                        assertEquals(State.RUNNING, owner.cancellationToken().state(), input);
                    }
                    for (long grace : List.of(0L, 100L)) {
                        if (grace != 0 && !interrupted && !done && !self) continue;
                        AtomicInteger requests = new AtomicInteger();
                        Runnable close = () -> ExecutionExitTracker.cancelAndAwaitExecutionExit(
                                requests::incrementAndGet, tracker, grace);
                        String input = "depth=" + depth + " interrupted=" + interrupted + " grace=" + grace;
                        if (interrupted) Thread.currentThread().interrupt();
                        if (self) assertThrows(IllegalStateException.class, close::run, input);
                        else close.run();
                        assertEquals(self ? 0 : 1, requests.get(), input);
                        assertEquals(interrupted, Thread.interrupted(), input);
                        assertEquals(done, tracker.isDone(), input);
                    }
                }
            } finally {
                Thread.interrupted();
                TaskExecutionContext.restore(previous);
            }
        }
        if (slot != null) slot.skipped();
        assertTrue(tracker.isDone());
    }

    @ParameterizedTest
    @ValueSource(strings = {"success", "failure", "cancellation"})
    void barriersDistinguishASettledInputFromAnImpossibleWaitFailure(String outcome) throws Exception {
        for (boolean guaranteed : List.of(true, false)) {
            for (boolean immediate : List.of(true, false)) {
                SettableFuture<Object> source = SettableFuture.create();
                String label = guaranteed ? "exit" : null;
                String input = "guaranteed=" + guaranteed + " immediate=" + immediate;
                Runnable settle = () -> {
                    if (outcome.equals("success")) source.set(null);
                    else if (outcome.equals("failure")) source.setException(new Exception());
                    else source.cancel(false);
                };
                AtomicInteger reads = new AtomicInteger();
                ListenableFuture<Object> barrier = new SimpleForwardingListenableFuture<Object>(source) {
                    @Override
                    public @Nullable Object get(long timeout, TimeUnit unit)
                            throws ExecutionException, InterruptedException, TimeoutException {
                        reads.incrementAndGet();
                        settle.run();
                        return super.get(timeout, unit);
                    }
                };
                assertFalse(ExecutionExitTracker.awaitSettled(barrier, 0, System.nanoTime(), label), input);
                assertFalse(source.isDone(), input);
                if (immediate) settle.run();
                long budget = TimeUnit.SECONDS.toNanos(5);
                if (guaranteed && !immediate && !outcome.equals("success")) {
                    AssertionError error = assertThrows(
                            AssertionError.class,
                            () -> ExecutionExitTracker.awaitSettled(barrier, budget, System.nanoTime(), label),
                            input);
                    assertEquals(
                            outcome.equals("failure") ? ExecutionException.class : CancellationException.class,
                            verifyNotNull(error.getCause()).getClass(),
                            input);
                } else assertTrue(ExecutionExitTracker.awaitSettled(barrier, budget, System.nanoTime(), label), input);
                assertEquals(immediate ? 0 : 1, reads.get(), input);
                assertEquals(outcome.equals("cancellation"), source.isCancelled(), input);
                assertTrue(ExecutionExitTracker.awaitSettled(barrier, 0, System.nanoTime(), label), input);
            }
        }
    }
}
