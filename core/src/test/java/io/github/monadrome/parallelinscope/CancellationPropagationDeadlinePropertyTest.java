package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.collect.Collections2;
import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationToken.State;
import io.github.monadrome.parallelinscope.DeadlineCases.Clock;
import java.math.BigInteger;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.LockSupport;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Properties of {@code design/cancellation-propagation.md}. */
class CancellationPropagationDeadlinePropertyTest {
    private static final BigInteger MAX_NANOS = BigInteger.valueOf(Long.MAX_VALUE);
    private static final BigInteger LAST_FINITE = MAX_NANOS.subtract(BigInteger.ONE);
    private static final ImmutableList<Long> READINGS = ImmutableList.of(
            Long.MIN_VALUE,
            Long.MIN_VALUE + 1,
            -2L,
            -1L,
            0L,
            1L,
            2L,
            Long.MAX_VALUE / 2,
            Long.MAX_VALUE - 2,
            Long.MAX_VALUE - 1,
            Long.MAX_VALUE);

    @Test
    void inheritedDeadlinePreservesTheCeilingAtEveryClockReading() {
        for (long now : READINGS) {
            for (long ceiling : READINGS) {
                assertThat(MultiTaskContext.resolveDeadlineNanos(null, ceiling, now))
                        .as("inherited, now=%s, ceiling=%s", now, ceiling)
                        .isEqualTo(ceiling);
            }
        }
    }

    @Test
    void explicitTimeoutRespectsBothTheFiniteLimitAndTheEnclosingDeadline() {
        Duration maxNanos = Duration.ofNanos(Long.MAX_VALUE);
        for (Duration timeout : ImmutableList.of(
                Duration.ofNanos(1),
                Duration.ofNanos(2),
                Duration.ofSeconds(1),
                maxNanos.minusNanos(1),
                maxNanos,
                maxNanos.plusNanos(1),
                Duration.ofSeconds(Long.MAX_VALUE))) {
            // A negative clock reading distinguishes saturating the duration before addition
            // from adding the full duration and then clamping only the sum.
            BigInteger nanos = BigInteger.valueOf(timeout.getSeconds())
                    .multiply(BigInteger.TEN.pow(9))
                    .add(BigInteger.valueOf(timeout.getNano()))
                    .min(MAX_NANOS);
            for (long now : READINGS) {
                BigInteger deadline = BigInteger.valueOf(now).add(nanos).min(LAST_FINITE);
                for (long ceiling : READINGS) {
                    assertThat(MultiTaskContext.resolveDeadlineNanos(timeout, ceiling, now))
                            .as("timeout=%s, now=%s, ceiling=%s", timeout, now, ceiling)
                            .isEqualTo(deadline.min(BigInteger.valueOf(ceiling)).longValueExact());
                }
            }
        }
    }

    private static final UnitSpec INHERIT = BatchOptions.inheritTimeout("child").spec();

    @Test
    void resolutionRequiresAnActualSourceAndPreservesEvenExpiredCeilings() {
        for (long now : new long[] {-1, 0, 5, Long.MAX_VALUE}) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> MultiTaskContext.resolve(
                            MultiTaskContext.resolution(INHERIT, 1).resolutionTimeNanos(now)));
            for (long cap : new long[] {Long.MIN_VALUE, -1, 0, 4, 5, Long.MAX_VALUE}) {
                var child = MultiTaskContext.resolve(MultiTaskContext.resolution(INHERIT, 1)
                        .resolutionTimeNanos(now)
                        .deadlineCeilingNanos(cap));
                assertThat(child.deadlineNanos())
                        .as("now=%s, ceiling=%s", now, cap)
                        .isEqualTo(cap);
                assertThat(child.cancellationToken().deadlineNanos()).isEqualTo(cap);
            }
        }
    }

    @Test
    void elapsedTimeSinceResolutionConsumesBudgetRegardlessOfClockSteps() {
        for (long step : new long[] {1, 2, 4, 8}) {
            var clock = new ManualClock();
            clock.advance(Duration.ofNanos(3));
            var spec = BatchOptions.timeout("scope", Duration.ofNanos(10)).spec();
            var context = MultiTaskContext.resolve(
                    MultiTaskContext.resolution(spec, 1).ticker(clock.ticker()).resolutionTimeNanos(1));
            for (long elapsed = 0; elapsed <= 16; elapsed += step) {
                assertThat(context.deadlineNanos()).isEqualTo(11L);
                assertThat(context.remaining())
                        .as("elapsed=%s, step=%s", elapsed, step)
                        .isEqualTo(Duration.ofNanos(Math.max(0, 8 - elapsed)));
                clock.advance(Duration.ofNanos(step));
            }
        }
    }

    @Test
    void finiteRemainingTimeIsInvariantUnderRepresentableTranslation() {
        for (long first : new long[] {Long.MIN_VALUE, -5, 0, 1, Long.MAX_VALUE - 2}) {
            for (long last : new long[] {Long.MIN_VALUE + 1, -1, 0, 4, Long.MAX_VALUE - 1}) {
                BigInteger distance = BigInteger.valueOf(last).subtract(BigInteger.valueOf(first));
                long expected = distance.max(BigInteger.ZERO)
                        .min(BigInteger.valueOf(Long.MAX_VALUE))
                        .longValueExact();
                for (long offset : new long[] {-5, -1, 0, 1, 5}) {
                    BigInteger start = BigInteger.valueOf(first).add(BigInteger.valueOf(offset));
                    BigInteger end = BigInteger.valueOf(last).add(BigInteger.valueOf(offset));
                    if (start.bitLength() > 63 || end.bitLength() > 63 || end.longValue() == Long.MAX_VALUE) continue;
                    assertThat(Deadlines.remaining(end.longValueExact(), start.longValueExact()))
                            .as("from=%s, until=%s, offset=%s", first, last, offset)
                            .isEqualTo(expected);
                }
            }
        }
    }

    @Test
    void signedNanosecondsSaturateOnlyOutsideTheLongRange() {
        for (long seconds : new long[] {-9223372037L, -9223372036L, 0, 9223372036L, 9223372037L}) {
            for (int nanos :
                    new int[] {0, 1, 145224191, 145224192, 145224193, 854775806, 854775807, 854775808, 999999999}) {
                BigInteger exact = BigInteger.valueOf(seconds)
                        .multiply(BigInteger.TEN.pow(9))
                        .add(BigInteger.valueOf(nanos));
                long expected = exact.max(BigInteger.valueOf(Long.MIN_VALUE))
                        .min(BigInteger.valueOf(Long.MAX_VALUE))
                        .longValueExact();
                var duration = Duration.ofSeconds(seconds, nanos);
                long actual = Deadlines.saturatedNanos(duration);
                assertThat(actual).as("duration=%s", duration).isEqualTo(expected);
                boolean advances = exact.compareTo(BigInteger.valueOf(Long.MIN_VALUE)) >= 0
                        && exact.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) < 0;
                assertThat(Deadlines.saturatedNanos(duration.plusNanos(1)))
                        .as("one nanosecond after %s", duration)
                        .isEqualTo(advances ? actual + 1 : actual);
            }
        }
    }

    @Test
    void tokenAndTaskReadTheRootClockAndTheEarliestDeadlineOnTheirPath() {
        for (long root : DeadlineCases.EDGES) {
            for (long middle : DeadlineCases.EDGES) {
                for (long last : DeadlineCases.EDGES) {
                    Clock domain = new Clock();
                    Clock foreign = new Clock();
                    CancellationToken parent = new CancellationToken(null, root, domain);
                    CancellationToken child = new CancellationToken(parent, middle, foreign);
                    CancellationToken leaf = new CancellationToken(child, last, foreign);
                    Task<?> task = Task.of("leaf", leaf, SettableFuture.create());
                    long deadline = Collections.min(List.of(root, middle, last));
                    long previous = DeadlineCases.MAX;
                    for (long now : DeadlineCases.EDGES) {
                        String input = List.of(root, middle, last).toString() + " at " + now;
                        domain.now = now;
                        foreign.now = Long.MIN_VALUE;
                        Duration expected = Duration.ofNanos(DeadlineCases.distance(deadline, now));
                        assertEquals(deadline, leaf.deadlineNanos(), input);
                        assertEquals(deadline, task.deadlineNanos(), input);
                        Duration observed = leaf.remaining();
                        assertEquals(expected, observed, input);
                        assertEquals(expected, task.remaining(), input);
                        foreign.now = DeadlineCases.MAX;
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
        for (long deadline : now == DeadlineCases.MAX
                ? List.of(DeadlineCases.MAX - 1)
                : List.of(DeadlineCases.MAX - 1, DeadlineCases.MAX)) {
            Clock domain = new Clock();
            domain.now = now;
            MultiTaskContext unit = MultiTaskContext.resolve(MultiTaskContext.resolution(
                            BatchOptions.inheritTimeout("leaf").spec(), 1)
                    .deadlineCeilingNanos(deadline)
                    .ticker(domain));
            CancellationToken token = unit.cancellationToken();
            boolean expired = deadline != DeadlineCases.MAX && now >= deadline;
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
            // The unbound root still owns this deadline. Only the child supplies an alarm.
            State owner = source.equals("parent")
                    ? State.CANCELLED
                    : source.equals("none") && now >= 2 ? State.TIMEOUT : State.RUNNING;
            State expected = source.equals("request")
                    ? State.CANCELLED
                    : owner == State.RUNNING ? State.RUNNING : State.PROPAGATED_CANCELLED;
            assertEquals(owner, root.state(), input);
            assertEquals(expected != State.RUNNING, all.isDone(), input);
            assertEquals(expected, token.state(), input);
            assertEquals(expected != State.RUNNING, work.isCancelled(), input);
            assertEquals(expected == State.RUNNING ? 1 : 0, clock.pendingHandles(), input);
            clock.advance(Duration.ofNanos(1));
            assertTrue(work.isCancelled(), input);
            work.run();
            assertEquals(0, entries.get(), input);
            assertEquals(source.equals("none") ? State.TIMEOUT : owner, root.state(), input);
            assertEquals(source.equals("request") ? State.CANCELLED : State.PROPAGATED_CANCELLED, token.state(), input);
            assertEquals(source.equals("request") ? State.CANCELLED : root.state(), token.originState(), input);
            assertEquals(source.equals("request"), token.cancelledByCaller(), input);
            assertEquals(0, clock.pendingHandles(), input);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void childEnforcesItsRemainingBudgetAfterTheParentSucceeds(boolean bindBeforeSuccess) {
        ManualClock clock = new ManualClock();
        CancellationToken parent = new CancellationToken(null, 3, clock.ticker());
        SettableFuture<Object> parentWork = SettableFuture.create();
        assertFalse(ScopeJoin.bind(parent, List.of(parentWork), Futures.immediateVoidFuture(), clock.scheduler())
                .isDone());
        clock.advance(Duration.ofNanos(1));
        if (!bindBeforeSuccess) assertTrue(parentWork.set(null));
        CancellationToken child = new CancellationToken(parent);
        SettableFuture<Object> childWork = SettableFuture.create();
        var all = ScopeJoin.bind(child, List.of(childWork), Futures.immediateVoidFuture(), clock.scheduler());
        if (bindBeforeSuccess) {
            assertEquals(1, clock.pendingHandles());
            assertTrue(parentWork.set(null));
        }
        assertEquals(State.COMPLETED, parent.state());
        assertEquals(1, clock.pendingHandles());
        clock.advance(Duration.ofNanos(1));
        assertEquals(State.RUNNING, child.state());
        assertFalse(childWork.isDone());
        assertFalse(all.isDone());
        clock.advance(Duration.ofNanos(1));
        assertEquals(State.TIMEOUT, child.state());
        assertTrue(childWork.isCancelled());
        assertTrue(all.isDone());
        assertEquals(State.COMPLETED, parent.state());
        assertEquals(0, clock.pendingHandles());
    }

    @Test
    void expiryDuringFirstTimerInstallationBeatsAReadySuccessAndRetiresTheHandle() {
        ManualClock clock = new ManualClock();
        ScheduledExecutorService timer = mock(ScheduledExecutorService.class);
        ScheduledFuture<?> handle = mock(ScheduledFuture.class);
        when(handle.cancel(false)).thenReturn(true);
        when(timer.schedule(any(Runnable.class), eq(1L), eq(TimeUnit.NANOSECONDS)))
                .thenAnswer(ignored -> {
                    clock.advanceWithoutFiring(Duration.ofNanos(2));
                    return handle;
                });
        CancellationToken token = new CancellationToken(null, 1, clock.ticker(), timer);
        SettableFuture<Void> submission = SettableFuture.create();
        var all = ScopeJoin.bind(token, List.of(Futures.immediateVoidFuture()), submission, timer);

        assertEquals(2, clock.read());
        assertAll(
                () -> assertEquals(State.TIMEOUT, token.state()),
                () -> assertTrue(submission.isCancelled()),
                () -> assertTrue(all.isCancelled()),
                () -> verify(handle).cancel(false));
    }

    @Test
    void aChildBindingDuringLastReleaseMustObserveExpiryBeforeAcceptingSuccess() throws Exception {
        ManualClock clock = new ManualClock();
        ScheduledExecutorService timer = mock(ScheduledExecutorService.class);
        ScheduledFuture<?> handle = mock(ScheduledFuture.class);
        when(timer.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
                .thenAnswer(ignored -> handle)
                .thenThrow(new RejectedExecutionException("timer retired at cutoff"));
        CancellationToken parent = new CancellationToken(null, 1, clock.ticker(), timer);
        CancellationToken child = new CancellationToken(parent);
        SettableFuture<Void> parentWork = SettableFuture.create();
        SettableFuture<Void> submission = SettableFuture.create();
        var binding = new FutureTask<>(
                () -> ScopeJoin.bind(child, List.of(Futures.immediateVoidFuture()), submission, timer));
        Thread binder = new Thread(binding, "child-binder");
        binder.setDaemon(true);
        when(handle.cancel(false)).thenAnswer(ignored -> {
            binder.start();
            // Registration is the only condition wait in this bind. Its first clock read
            // must see a live budget before the parent's last release crosses the cutoff.
            await().atMost(5, TimeUnit.SECONDS).until(() -> LockSupport.getBlocker(binder) instanceof Condition);
            clock.advanceWithoutFiring(Duration.ofNanos(1));
            return true;
        });
        assertFalse(ScopeJoin.bind(parent, List.of(parentWork), Futures.immediateVoidFuture(), timer)
                .isDone());
        try {
            assertTrue(parentWork.set(null));
            var all = binding.get(5, TimeUnit.SECONDS);
            assertEquals(1, clock.read());
            assertEquals(State.COMPLETED, parent.state());
            assertAll(
                    () -> assertEquals(State.TIMEOUT, child.state()),
                    () -> assertTrue(submission.isCancelled()),
                    () -> assertTrue(all.isCancelled()),
                    () -> verify(timer).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)));
        } finally {
            binding.cancel(true);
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
