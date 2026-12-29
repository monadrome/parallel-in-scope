package io.github.monadrome.parallelinscope;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.base.Ticker;
import com.google.common.collect.Collections2;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationToken.State;
import java.math.BigInteger;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** All clock readings and timer dispatches are controlled by the test. */
class TokenDeadlinePropertyTest {
    private static final long MAX = Long.MAX_VALUE;
    private static final long[] EDGES = {Long.MIN_VALUE, -3, 0, 1, MAX - 2, MAX - 1, MAX};

    private static final class Clock extends Ticker {
        long now;

        @Override
        public long read() {
            return now;
        }
    }

    private static long distance(long deadline, long now) {
        if (deadline == MAX) return MAX;
        return BigInteger.valueOf(deadline)
                .subtract(BigInteger.valueOf(now))
                .max(BigInteger.ZERO)
                .min(BigInteger.valueOf(MAX))
                .longValueExact();
    }

    @Test
    void tokenAndTaskReadTheRootClockAndTheEarliestDeadlineOnTheirPath() {
        for (long root : EDGES) {
            for (long middle : EDGES) {
                for (long last : EDGES) {
                    Clock domain = new Clock();
                    Clock foreign = new Clock();
                    CancellationToken parent = new CancellationToken(null, root, domain);
                    CancellationToken child = new CancellationToken(parent, middle, foreign);
                    CancellationToken leaf = new CancellationToken(child, last, foreign);
                    Task<?> task = Task.of("leaf", leaf, SettableFuture.create());
                    long deadline = Collections.min(List.of(root, middle, last));
                    long previous = MAX;
                    for (long now : EDGES) {
                        String input = List.of(root, middle, last).toString() + " at " + now;
                        domain.now = now;
                        foreign.now = Long.MIN_VALUE;
                        Duration expected = Duration.ofNanos(distance(deadline, now));
                        assertEquals(deadline, leaf.deadlineNanos(), input);
                        assertEquals(deadline, task.deadlineNanos(), input);
                        Duration observed = leaf.remaining();
                        assertEquals(expected, observed, input);
                        assertEquals(expected, task.remaining(), input);
                        foreign.now = MAX;
                        assertEquals(expected, leaf.remaining(), input);
                        assertTrue(observed.toNanos() <= previous, input);
                        previous = observed.toNanos();
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {Long.MAX_VALUE - 2, Long.MAX_VALUE - 1, Long.MAX_VALUE})
    void largestFiniteDeadlineExpiresInclusively(long now) {
        // The sentinel is only a control at finite clock readings.
        for (long deadline : now == MAX ? List.of(MAX - 1) : List.of(MAX - 1, MAX)) {
            Clock domain = new Clock();
            domain.now = now;
            MultiTaskContext unit = MultiTaskContext.resolve(MultiTaskContext.resolution(
                            BatchOptions.inheritTimeout("leaf").spec(), 1)
                    .deadlineCeilingNanos(deadline)
                    .ticker(domain));
            CancellationToken token = unit.cancellationToken();
            boolean expired = deadline != MAX && now >= deadline;
            assertEquals(expired, token.deadlineExpired(), "deadline=" + deadline);
            TaskExecutionContext previous = TaskExecutionContext.install(new TaskExecutionContext(unit, 0, 0));
            try {
                if (expired) assertThrows(CheckpointCancellation.class, Checkpoints::checkpoint);
                else Checkpoints.checkpoint();
                assertEquals(expired ? State.TIMEOUT : State.RUNNING, token.state(), "deadline=" + deadline);
            } finally {
                TaskExecutionContext.restore(previous);
            }
        }
    }

    @Test
    void explicitGraceOverridesTheFiniteBudgetEvenWhenTheRemainingDistanceSaturates() {
        for (long deadline : EDGES) {
            Clock domain = new Clock();
            for (long now : EDGES) {
                domain.now = now;
                CancellationToken token = new CancellationToken(null, deadline, domain);
                String input = "deadline=" + deadline + " now=" + now;
                for (Duration grace :
                        Arrays.asList(null, Duration.ZERO, Duration.ofNanos(7), Duration.ofSeconds(MAX))) {
                    long configured = grace == null
                            ? 0
                            : BigInteger.valueOf(grace.getSeconds())
                                    .multiply(BigInteger.TEN.pow(9))
                                    .add(BigInteger.valueOf(grace.getNano()))
                                    .min(BigInteger.valueOf(MAX))
                                    .longValueExact();
                    long expected = grace != null || deadline == MAX ? configured : distance(deadline, now);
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

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTimerDispatchedInsideNotificationFollowsItsBindingPolicy(boolean race) {
        for (int required = 1; required <= 3; required++) {
            ManualClock clock = new ManualClock();
            CancellationToken token = new CancellationToken(null, 1, clock.ticker());
            String input = "required=" + required;
            List<SettableFuture<Object>> winners = new ArrayList<>();
            for (int i = 0; i < required; i++) winners.add(SettableFuture.create());
            SettableFuture<Object> pending = SettableFuture.create();
            if (race) {
                List<SettableFuture<Object>> candidates = new ArrayList<>(winners);
                candidates.add(pending);
                assertFalse(PreparedStates.raceOver(
                                token, PreparedStates.batchOver(token, candidates), required, clock.scheduler())
                        .isDone());
            } else {
                assertFalse(ScopeJoin.bind(token, winners, pending, clock.scheduler())
                        .isDone());
            }
            List<Boolean> inside = new ArrayList<>();
            token.addStateListener(state -> {
                clock.advance(Duration.ofNanos(1));
                inside.add(pending.isDone());
            });
            for (SettableFuture<Object> winner : winners) {
                assertEquals(1, clock.pendingHandles(), input);
                assertEquals(State.RUNNING, token.state(), input);
                assertFalse(pending.isDone(), input);
                assertTrue(winner.set(null), input);
            }
            assertEquals(List.of(!race), inside, input);
            assertTrue(pending.isCancelled(), input);
            assertEquals(race ? State.QUORUM_REACHED : State.COMPLETED, token.state(), input);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void nearestCommittedAncestorWinsDuringNestedNotifications(boolean nearerTimeout) {
        for (State farther : List.of(State.CANCELLED, State.TIMEOUT, State.FAIL_FAST)) {
            ManualClock clock = new ManualClock();
            CancellationToken root = new CancellationToken(null, 1, clock.ticker());
            CancellationToken parent = new CancellationToken(root);
            MultiTaskContext unit = MultiTaskContext.resolve(MultiTaskContext.resolution(
                            BatchOptions.inheritTimeout("leaf").spec(), 1)
                    .cancellationParent(parent)
                    .deadlineCeilingNanos(1));
            CancellationToken leaf = unit.cancellationToken();
            List<State> seen = new ArrayList<>();
            parent.addStateListener(state -> {
                TaskExecutionContext previous = TaskExecutionContext.install(new TaskExecutionContext(unit, 0, 0));
                try {
                    Checkpoints.checkpoint();
                } catch (CheckpointCancellation expected) {
                    seen.add(leaf.ancestorCancellation());
                    seen.add(leaf.originState());
                } finally {
                    TaskExecutionContext.restore(previous);
                }
            });
            root.addStateListener(state -> {
                if (nearerTimeout) parent.timeoutCancel();
                else parent.cancel();
            });
            clock.advanceWithoutFiring(Duration.ofNanos(1));
            if (farther == State.TIMEOUT) root.timeoutCancel();
            else if (farther == State.FAIL_FAST) root.failFastCancel();
            else root.cancel();
            State nearest = nearerTimeout ? State.TIMEOUT : State.CANCELLED;
            String input = "root=" + farther;
            assertEquals(farther, root.state(), input);
            assertEquals(nearest, parent.state(), input);
            assertEquals(List.of(nearest, nearest), seen, input);
            assertEquals(State.PROPAGATED_CANCELLED, leaf.state(), input);
            assertEquals(nearest, leaf.originState(), input);
            assertEquals(nearest, new CancellationToken(leaf).originState(), input);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "parent", "request"})
    void bindingUsesTheFirstDecisionAtTheExactDeadlineBoundary(String source) {
        for (long now = 1; now <= 3; now++) {
            String input = "now=" + now;
            ManualClock clock = new ManualClock();
            CancellationToken root = new CancellationToken(null, 2, clock.ticker());
            CancellationToken token = new CancellationToken(root);
            SettableFuture<Object> request = SettableFuture.create();
            token.cancelOn(request);
            if (source.equals("request")) request.set(null);
            if (source.equals("parent")) root.cancel();
            clock.advanceWithoutFiring(Duration.ofNanos(now));
            AtomicInteger entries = new AtomicInteger();
            ExecutionPhaseHintFuture<Integer> work = ExecutionPhaseHintFuture.create(entries::incrementAndGet);
            var all = ScopeJoin.bind(token, List.of(work), Futures.immediateVoidFuture(), clock.scheduler());
            State expected = source.equals("parent")
                    ? State.PROPAGATED_CANCELLED
                    : source.equals("request") ? State.CANCELLED : now >= 2 ? State.TIMEOUT : State.RUNNING;
            assertEquals(expected != State.RUNNING, all.isDone(), input);
            assertEquals(expected, token.state(), input);
            assertEquals(expected != State.RUNNING, work.isCancelled(), input);
            assertEquals(expected == State.RUNNING ? 1 : 0, clock.pendingHandles(), input);
            clock.advance(Duration.ofNanos(1));
            assertTrue(work.isCancelled(), input);
            work.run();
            assertEquals(0, entries.get(), input);
            assertEquals(expected == State.RUNNING ? State.TIMEOUT : expected, token.state(), input);
            assertEquals(source.equals("request"), token.cancelledByCaller(), input);
        }
    }

    /** Records the handoff without starting any scheduler threads. */
    private static final class Timer extends ScheduledThreadPoolExecutor {
        final RejectedExecutionException failure = new RejectedExecutionException();
        final List<Long> delays = new ArrayList<>();
        final ManualClock clock = new ManualClock();

        @Nullable
        Runnable reject;

        Timer() {
            super(1);
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            delays.add(unit.toNanos(delay));
            if (reject != null) {
                reject.run();
                throw failure;
            }
            return clock.scheduler().schedule(command, delay, unit);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"accept", "reject", "cancelThenReject", "alreadyCancelled"})
    void theInheritedTimerHasFirstRefusalAndOnlyALiveTokenNeedsAFallback(String primary) {
        for (String next : List.of("same", "accept", "reject")) {
            Timer domain = new Timer();
            Timer fallback = new Timer();
            try {
                boolean same = next.equals("same");
                CancellationToken root = new CancellationToken(null, 7, domain.clock.ticker(), domain);
                CancellationToken token = new CancellationToken(root);
                boolean preCancelled = primary.equals("alreadyCancelled");
                boolean rejected = primary.equals("reject") || primary.equals("cancelThenReject");
                if (preCancelled) token.cancel();
                if (rejected) domain.reject = primary.equals("cancelThenReject") ? token::cancel : () -> {};
                if (next.equals("reject")) fallback.reject = () -> {};
                SettableFuture<Object> work = SettableFuture.create();
                Executable bind = () ->
                        ScopeJoin.bind(token, List.of(work), Futures.immediateVoidFuture(), same ? domain : fallback);
                if (primary.equals("reject") && !next.equals("accept")) {
                    assertSame(domain.failure, assertThrows(RejectedExecutionException.class, bind, next), next);
                    assertFalse(work.isDone(), next);
                } else {
                    assertDoesNotThrow(bind, next);
                    boolean live = !preCancelled && !primary.equals("cancelThenReject");
                    assertEquals(!live, work.isCancelled(), next);
                    assertEquals(live ? 1 : 0, domain.clock.pendingHandles() + fallback.clock.pendingHandles(), next);
                    work.set(null);
                    assertEquals(0, domain.clock.pendingHandles() + fallback.clock.pendingHandles(), next);
                }
                assertEquals(preCancelled ? List.of() : List.of(7L), domain.delays, next);
                assertEquals(rejected && !same ? List.of(7L) : List.of(), fallback.delays, next);
            } finally {
                domain.shutdownNow();
                fallback.shutdownNow();
            }
        }
    }

    @Test
    void eachRetiringBindingRevokesOnlyItsOwnTimer() {
        for (List<String> order : Collections2.permutations(List.of("success", "failure", "cancel", "expiry"))) {
            ManualClock clock = new ManualClock();
            List<CancellationToken> tokens = new ArrayList<>();
            List<SettableFuture<Object>> work = new ArrayList<>();
            for (int i = 0; i < order.size(); i++) {
                CancellationToken token = new CancellationToken(null, i + 1, clock.ticker());
                SettableFuture<Object> job = SettableFuture.create();
                tokens.add(token);
                work.add(job);
                assertFalse(ScopeJoin.bind(token, List.of(job), Futures.immediateVoidFuture(), clock.scheduler())
                        .isDone());
            }
            int live = order.size();
            for (int i = 0; i < order.size(); i++) {
                String action = order.get(i);
                if (action.equals("expiry")) continue;
                if (action.equals("success")) work.get(i).set(null);
                else if (action.equals("failure")) work.get(i).setException(new Exception());
                else tokens.get(i).cancel();
                String input = order + " after " + action;
                assertEquals(--live, clock.pendingHandles(), input);
                tokens.get(i).releaseDeadline();
                tokens.get(i).releaseDeadline();
                assertEquals(live, clock.pendingHandles(), input);
            }
            clock.advance(Duration.ofNanos(order.indexOf("expiry") + 1));
            assertEquals(0, clock.pendingHandles(), order.toString());
            for (int i = 0; i < order.size(); i++) {
                assertEquals(
                        order.get(i).equals("expiry"), tokens.get(i).state() == State.TIMEOUT, order + " token=" + i);
            }
        }
    }
}
