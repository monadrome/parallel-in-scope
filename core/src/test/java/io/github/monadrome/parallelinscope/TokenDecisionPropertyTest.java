package io.github.monadrome.parallelinscope;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.collect.Collections2;
import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationToken.State;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Exercises ordinary and quorum decisions through their real binding entry points. */
class TokenDecisionPropertyTest {
    enum Decision {
        SUCCESS(State.COMPLETED, null),
        FAILURE(State.FAIL_FAST, CancellationReason.Kind.ABORTED_BY_FAIL_FAST),
        QUORUM(State.QUORUM_REACHED, CancellationReason.Kind.QUORUM_REACHED),
        EXPLICIT(State.CANCELLED, CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE),
        TIMEOUT(State.TIMEOUT, CancellationReason.Kind.DEADLINE_EXCEEDED);

        final State state;
        final CancellationReason.@Nullable Kind reason;

        Decision(State state, CancellationReason.@Nullable Kind reason) {
            this.state = state;
            this.reason = reason;
        }

        void decide(CancellationToken token) {
            ManualClock clock = new ManualClock();
            SettableFuture<Object> work = SettableFuture.create();
            if (this == QUORUM) {
                assertFalse(PreparedStates.raceOver(
                                token, PreparedStates.batchOver(token, List.of(work)), 1, clock.scheduler())
                        .isDone());
                assertTrue(work.set(null));
            } else if (this == SUCCESS || this == FAILURE) {
                assertFalse(ScopeJoin.bind(token, List.of(work), Futures.immediateVoidFuture(), clock.scheduler())
                        .isDone());
                assertTrue(this == SUCCESS ? work.set(null) : work.setException(new Exception()));
            } else if (this == TIMEOUT) {
                token.timeoutCancel();
            } else {
                token.cancel();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void firstDecisionSurvivesEveryLaterRequest(boolean race) throws Exception {
        for (List<String> order : Collections2.permutations(List.of("value", "failure", "cancel", "timeout"))) {
            CancellationToken token = CancellationToken.create();
            List<State> notifications = new ArrayList<>();
            token.addStateListener(notifications::add);
            SettableFuture<Object> first = SettableFuture.create();
            SettableFuture<Object> other = SettableFuture.create();
            ManualClock clock = new ManualClock();
            if (race) {
                assertFalse(PreparedStates.raceOver(
                                token, PreparedStates.batchOver(token, List.of(first, other)), 1, clock.scheduler())
                        .isDone());
            } else {
                assertFalse(
                        ScopeJoin.bind(token, List.of(first, other), Futures.immediateVoidFuture(), clock.scheduler())
                                .isDone());
            }

            Object value = new Object();
            Exception failure = new Exception();
            State expected = State.RUNNING;
            String winner = order.get(0);
            for (String action : order) {
                String step = order + " at " + action;
                boolean wins = expected == State.RUNNING;
                switch (action) {
                    case "value":
                        assertEquals(wins, first.set(value), step);
                        if (!race) assertEquals(wins, other.set(null), step);
                        if (wins) expected = race ? State.QUORUM_REACHED : State.COMPLETED;
                        break;
                    case "failure":
                        assertEquals(wins, first.setException(failure), step);
                        if (race) assertEquals(wins, other.setException(failure), step);
                        if (wins) expected = State.FAIL_FAST;
                        break;
                    case "cancel":
                        token.cancel();
                        if (wins) expected = State.CANCELLED;
                        break;
                    case "timeout":
                        token.timeoutCancel();
                        if (wins) expected = State.TIMEOUT;
                        break;
                    default:
                        throw new AssertionError(action);
                }
                assertEquals(expected, token.state(), step);
                assertEquals(List.of(expected), notifications, step);
                if (winner.equals("value")) {
                    assertSame(value, Futures.getDone(first), step);
                    assertEquals(race, other.isCancelled(), step);
                } else if (winner.equals("failure")) {
                    assertSame(
                            failure,
                            assertThrows(ExecutionException.class, () -> Futures.getDone(first), step)
                                    .getCause(),
                            step);
                    assertEquals(!race, other.isCancelled(), step);
                } else {
                    assertTrue(first.isCancelled() && other.isCancelled(), step);
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Decision.class)
    void propagationStopsAtDecidedNodesAndPreservesEachSubtreeOrigin(Decision rootDecision) {
        for (Decision middle :
                Arrays.asList(null, Decision.SUCCESS, Decision.EXPLICIT, Decision.FAILURE, Decision.TIMEOUT)) {
            String input = "middle=" + middle;
            CancellationToken root = CancellationToken.create();
            CancellationToken child = new CancellationToken(root);
            CancellationToken leaf = new CancellationToken(child);
            CancellationToken sibling = new CancellationToken(root);
            assertReason(root, null, input);
            if (middle != null) middle.decide(child);
            assertEquals(State.RUNNING, root.state(), input);
            assertEquals(State.RUNNING, sibling.state(), input);
            rootDecision.decide(root);
            assertEquals(rootDecision.state, root.state(), input);
            assertReason(root, rootDecision.reason, input);
            assertDescendant(sibling, rootDecision, input);
            assertDescendant(new CancellationToken(root), rootDecision, input);
            if (middle == null) {
                assertDescendant(child, rootDecision, input);
            } else {
                assertEquals(middle.state, child.state(), input);
                assertEquals(middle.state, child.originState(), input);
            }
            Decision nearest = middle != null ? middle : rootDecision;
            assertDescendant(leaf, nearest, input);
            assertDescendant(new CancellationToken(child), nearest, input);
        }
    }

    private static void assertDescendant(CancellationToken token, Decision source, String input) {
        boolean propagated = source != Decision.SUCCESS;
        assertEquals(propagated ? State.PROPAGATED_CANCELLED : State.RUNNING, token.state(), input);
        assertEquals(propagated ? source.state : State.RUNNING, token.originState(), input);
        CancellationReason.Kind reason = source == Decision.TIMEOUT
                ? CancellationReason.Kind.DEADLINE_EXCEEDED
                : CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE;
        assertReason(token, propagated ? reason : null, input);
    }

    private static void assertReason(
            CancellationToken token, CancellationReason.@Nullable Kind expected, String input) {
        for (CancellationReason fallback : Arrays.asList(null, CancellationReason.cancelledByCaller("fallback"))) {
            CancellationReason actual = TokenOutcomes.cancellationReason(token, "element", fallback);
            if (expected == null) {
                assertSame(fallback, actual, input);
            } else {
                assertNotNull(actual, input);
                assertEquals(expected, actual.kind(), input);
                assertEquals("element", actual.source(), input);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void callbacksSeeTheDecisionAndPendingWorkEvenWithReentryAndFailure(int throwingIndex) {
        for (State winner : List.of(State.CANCELLED, State.TIMEOUT, State.FAIL_FAST)) {
            CancellationToken token = CancellationToken.create();
            SettableFuture<Object> work = SettableFuture.create();
            assertFalse(
                    ScopeJoin.bind(token, List.of(work), Futures.immediateVoidFuture(), new ManualClock().scheduler())
                            .isDone());
            List<Integer> visits = new ArrayList<>();
            Consumer<State> removed = state -> visits.add(-1);
            token.addStateListener(removed);
            for (int i = 0; i < 3; i++) {
                int id = i;
                token.addStateListener(state -> {
                    token.cancel();
                    visits.add(state == winner && token.state() == state && !work.isDone() ? id : -2);
                    if (id == throwingIndex) throw new AssertionError("listener");
                });
            }
            token.removeStateListener(removed);
            if (winner == State.TIMEOUT) token.timeoutCancel();
            else if (winner == State.FAIL_FAST) token.failFastCancel();
            else token.cancel();
            token.addStateListener(state -> visits.add(-3));
            token.timeoutCancel();
            Collections.sort(visits);
            assertEquals(List.of(0, 1, 2), visits, winner.name());
            assertEquals(winner, token.state());
            assertTrue(work.isCancelled(), winner.name());
        }
    }

    private static final class Work extends FailurePreservingFuture<Object> {
        @Override
        protected String pendingToString() {
            return "pending";
        }
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void boundWorkReceivesInterruptionOnEitherSideOfBinding(JoinPolicy policy) throws Exception {
        for (String source : List.of("parent", "explicit", "request")) {
            for (boolean early : List.of(true, false)) {
                for (int completed = 0; completed < 3; completed++) {
                    String input = source + " early=" + early + " completed=" + completed;
                    CancellationToken parent = CancellationToken.create();
                    CancellationToken token = new CancellationToken(parent);
                    SettableFuture<Object> request = SettableFuture.create();
                    token.cancelOn(request);
                    Work submission = new Work();
                    List<Work> jobs = List.of(new Work(), new Work(), new Work());
                    Object value = new Object();
                    for (int i = 0; i < completed; i++) assertTrue(jobs.get(i).set(value), input);

                    Runnable cancel = () -> {
                        if (source.equals("parent")) parent.cancel();
                        else if (source.equals("request")) request.set(null);
                        else token.cancel();
                    };
                    if (early) cancel.run();
                    ListenableFuture<?> all =
                            ScopeJoin.bind(token, jobs, submission, new ManualClock().scheduler(), policy);
                    if (!early) cancel.run();

                    assertEquals(
                            source.equals("parent") ? State.PROPAGATED_CANCELLED : State.CANCELLED,
                            token.state(),
                            input);
                    assertEquals(source.equals("request"), token.cancelledByCaller(), input);
                    for (int i = 0; i < jobs.size(); i++) {
                        Work job = jobs.get(i);
                        if (i < completed) assertSame(value, Futures.getDone(job), input);
                        else assertTrue(job.isCancelled() && job.wasInterrupted(), input);
                    }
                    if (policy == JoinPolicy.FAIL_FAST)
                        assertTrue(submission.isCancelled() && submission.wasInterrupted(), input);
                    submission.set(null);
                    assertTrue(all.isDone(), input);
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void taskCompletionAndSubmissionCompletionHaveSeparateSignals(JoinPolicy policy) {
        for (int count = 0; count <= 3; count++) {
            for (int submitAt = 0; submitAt <= count; submitAt++) {
                List<Work> work = new ArrayList<>();
                for (int i = 0; i < count; i++) work.add(new Work());
                CancellationToken token = CancellationToken.create();
                Work submit = new Work();
                ListenableFuture<?> all = ScopeJoin.bind(token, work, submit, new ManualClock().scheduler(), policy);
                for (int step = 0; step <= count + 1; step++) {
                    String input = "count=" + count + " submission index=" + submitAt + " step=" + step;
                    int completed = step > submitAt ? step - 1 : step;
                    assertEquals(completed == count ? State.COMPLETED : State.RUNNING, token.state(), input);
                    assertEquals(step == count + 1, all.isDone(), input);
                    assertFalse(all.isCancelled(), input);
                    if (step == submitAt) submit.set(null);
                    else if (completed < count) work.get(completed).set(null);
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void losingFailFastStillInterruptsBeforeTheWinningListenerReturns(boolean directCancel) {
        for (int count : List.of(1, 2, 4)) {
            for (int index = 0; index <= count; index++) {
                CancellationToken token = CancellationToken.create();
                Work trigger = new Work();
                List<Work> siblings = new ArrayList<>();
                for (int i = 0; i < count; i++) siblings.add(new Work());
                List<Work> inputs = new ArrayList<>(siblings);
                inputs.add(index, trigger);
                Work submission = new Work();
                assertFalse(ScopeJoin.bind(token, inputs, submission, new ManualClock().scheduler())
                        .isDone());
                List<Boolean> stopped = new ArrayList<>();
                token.addStateListener(state -> {
                    if (directCancel) trigger.cancel(false);
                    else trigger.setException(new Exception());
                    stopped.add(siblings.stream().allMatch(sibling -> sibling.isCancelled() && sibling.wasInterrupted())
                            && submission.isCancelled()
                            && submission.wasInterrupted());
                });
                token.cancel();
                assertEquals(List.of(true), stopped, "siblings=" + count + " trigger=" + index);
                assertEquals(State.CANCELLED, token.state());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"success", "failure", "cancellation"})
    void sharedSourceAffectsOnlyLiveSubscriptions(String event) {
        for (int fireAt = 0; fireAt <= 3; fireAt++) {
            SettableFuture<Object> signal = SettableFuture.create();
            List<CancellationToken> tokens = new ArrayList<>();
            for (int i = 0; i <= 3; i++) {
                if (i == fireAt) {
                    if (event.equals("success")) assertTrue(signal.set(null));
                    else if (event.equals("failure")) assertTrue(signal.setException(new Exception()));
                    else assertTrue(signal.cancel(false));
                }
                CancellationToken next = CancellationToken.create();
                tokens.add(next);
                next.cancelOn(signal);
                if (i == 0 && fireAt > 0) Decision.SUCCESS.decide(next);
                if (i == 1) next.cancel();
                for (int j = 0; j <= i; j++) {
                    String input = "fireAt=" + fireAt + " registered=" + i + " token=" + j;
                    boolean retired = j < fireAt && j < 2;
                    assertEquals(i >= fireAt, signal.isDone(), input);
                    assertEquals(!retired && i >= fireAt, tokens.get(j).cancelledByCaller(), input);
                    State expected = retired
                            ? (j == 0 ? State.COMPLETED : State.CANCELLED)
                            : i >= fireAt ? State.CANCELLED : State.RUNNING;
                    assertEquals(expected, tokens.get(j).state(), input);
                }
            }
        }
    }

    private static boolean settle(SettableFuture<Void> source, String event) {
        if (event.equals("success")) return source.set(null);
        if (event.equals("failure")) return source.setException(new Exception());
        if (event.equals("cancellation")) return source.cancel(false);
        throw new AssertionError(event);
    }

    @ParameterizedTest
    @ValueSource(strings = {"success", "failure", "cancellation"})
    void registrationFailureDetachesEvenAnAlreadyStoredCallback(String event) {
        for (Throwable failure : List.of(new Exception(), new IllegalArgumentException(), new AssertionError())) {
            CancellationToken token = CancellationToken.create();
            SettableFuture<Void> signal = SettableFuture.create();
            ListenableFuture<Void> rejecting = new SimpleForwardingListenableFuture<Void>(signal) {
                @Override
                public void addListener(Runnable action, Executor executor) {
                    super.addListener(action, executor);
                    PreparedStates.throwUnchecked(failure);
                }
            };
            String input = failure.getClass().getName();
            assertSame(failure, assertThrows(Throwable.class, () -> token.cancelOn(rejecting)), input);
            assertTrue(settle(signal, event), input);
            assertEquals(State.RUNNING, token.state(), input);
            token.cancel();
            assertFalse(token.cancelledByCaller(), input);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sourceCompletionDuringNotificationCannotReattributeTheWinner(boolean callerFirst) {
        for (String event : List.of("success", "failure", "cancellation")) {
            CancellationToken token = CancellationToken.create();
            SettableFuture<Void> signal = SettableFuture.create();
            token.cancelOn(signal);
            List<Boolean> observed = new ArrayList<>();
            token.addStateListener(state -> {
                settle(signal, event);
                observed.add(token.cancelledByCaller());
            });
            if (callerFirst) assertTrue(settle(signal, event), event);
            token.cancel();
            assertTrue(signal.isDone(), event);
            assertEquals(event.equals("cancellation"), signal.isCancelled(), event);
            assertEquals(List.of(callerFirst), observed, event);
            assertEquals(State.CANCELLED, token.state(), event);
            assertEquals(callerFirst, token.cancelledByCaller(), event);
        }
    }
}
