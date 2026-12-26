package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Verify.verifyNotNull;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static io.github.monadrome.parallelinscope.CancellationToken.State.CANCELLED;
import static io.github.monadrome.parallelinscope.CancellationToken.State.COMPLETED;
import static io.github.monadrome.parallelinscope.CancellationToken.State.FAIL_FAST;
import static io.github.monadrome.parallelinscope.CancellationToken.State.PROPAGATED_CANCELLED;
import static io.github.monadrome.parallelinscope.CancellationToken.State.QUORUM_REACHED;
import static io.github.monadrome.parallelinscope.CancellationToken.State.RUNNING;
import static io.github.monadrome.parallelinscope.CancellationToken.State.TIMEOUT;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Ticker;
import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Internal cooperative cancellation token carrying a deadline for one task unit.
 *
 * <p>The token is the execution kernel's cancellation and attribution state. It is deliberately
 * package-private: no public member accepts or returns one, and the public attribution vocabulary
 * is {@link TaskTermination} with {@link CancellationReason} and {@link FailureCause}. A token may
 * be linked to a parent so that cancellation propagates to
 * child task groups, and a child never outlives its parent: the effective deadline is the minimum
 * of the requested deadline and the parent's. Before task submission, {@link #bind} connects the
 * token to prepared futures and enforces that deadline together with the scope's {@link
 * JoinPolicy}.
 */
final class CancellationToken {

    private static final Logger LOGGER = LoggerFactory.getLogger(CancellationToken.class);

    private final SettableFuture<Object> futureToken = SettableFuture.create();
    private final AtomicReference<State> state = new AtomicReference<>(RUNNING);
    private final @Nullable CancellationToken parent;
    private final long deadlineNanos;
    private final List<Consumer<State>> stateListeners = new CopyOnWriteArrayList<>();
    private final @Nullable ParentCancellationLink parentCancellationLink;
    private volatile @Nullable RequestCancellationLink requestCancellationLink;
    private volatile boolean cancelledByCaller;
    private volatile @Nullable ScheduledFuture<?> boundDeadline;
    private final Ticker ticker;
    private final @Nullable ScheduledExecutorService timeoutScheduler;

    /**
     * Creates a token linked to a parent, or a root token if {@code parent} is {@code null}.
     *
     * <p>This constructor is the single parent-propagation mechanism: when the parent's work is
     * cancelled, timed out, or fail-fast-cancelled, this token transitions to {@code
     * PROPAGATED_CANCELLED} and cancels its linked future, interrupting running work like every
     * other cancellation. No additional wiring in {@link #bind} or the caller is needed.
     *
     * @param parent the parent token, or {@code null} for a root token
     */
    CancellationToken(@Nullable CancellationToken parent) {
        this(parent, Long.MAX_VALUE);
    }

    /**
     * Creates a token with a deadline on the monotonic clock, linked to a parent or unlinked.
     *
     * <p>The effective deadline is the minimum of {@code deadlineNanos} and the parent's deadline,
     * so a child scope can only request an earlier deadline, never a later one.
     *
     * @param parent the parent token, or {@code null} for a root token
     * @param deadlineNanos the requested deadline in {@link System#nanoTime()} units
     */
    CancellationToken(@Nullable CancellationToken parent, long deadlineNanos) {
        this(parent, deadlineNanos, Ticker.systemTicker());
    }

    /**
     * Package-private root-clock seam: the given clock applies only when {@code parent} is null; a
     * child token always inherits its parent's clock, keeping one clock domain per token tree.
     */
    CancellationToken(@Nullable CancellationToken parent, long deadlineNanos, Ticker ticker) {
        this(parent, deadlineNanos, ticker, null);
    }

    /**
     * Root-clock-and-scheduler seam: the clock and its paired deadline scheduler apply only when
     * {@code parent} is null; a child token inherits both from its parent, so the whole tree shares
     * one clock domain and the scheduler that fires on it.
     */
    CancellationToken(
            @Nullable CancellationToken parent,
            long deadlineNanos,
            Ticker ticker,
            @Nullable ScheduledExecutorService timeoutScheduler) {
        this.parent = parent;
        this.ticker = parent == null ? Objects.requireNonNull(ticker, "ticker cannot be null") : parent.ticker;
        this.timeoutScheduler = parent == null ? timeoutScheduler : parent.timeoutScheduler;
        this.deadlineNanos = parent == null ? deadlineNanos : Math.min(deadlineNanos, parent.deadlineNanos());
        if (parent != null) {
            ParentCancellationLink link = new ParentCancellationLink(parent, this);
            this.parentCancellationLink = link;
            parent.futureToken.addListener(link::parentFinished, directExecutor());
        } else {
            this.parentCancellationLink = null;
        }
    }

    /** Creates an unlinked root token with no deadline. */
    CancellationToken() {
        this(null);
    }

    /**
     * Creates an unlinked root token with no deadline.
     *
     * @return a new cancellation token
     */
    static CancellationToken create() {
        return new CancellationToken();
    }

    /**
     * Returns the effective deadline in {@link System#nanoTime()} units; {@link Long#MAX_VALUE}
     * means no deadline.
     */
    long deadlineNanos() {
        return deadlineNanos;
    }

    /**
     * Returns the remaining duration until this token's deadline.
     *
     * <p>The result is never negative: an elapsed deadline reports {@link Duration#ZERO}. A token
     * without a deadline reports exactly {@link Duration#ofNanos Duration.ofNanos(Long.MAX_VALUE)},
     * the same {@link Long#MAX_VALUE} sentinel {@link #deadlineNanos()} uses — the duration is not
     * eroded by subtracting the current clock reading.
     *
     * @return the remaining duration, saturated at zero and at the no-deadline sentinel
     */
    Duration remaining() {
        return Duration.ofNanos(Deadlines.remaining(deadlineNanos, ticker.read()));
    }

    /** The monotonic clock of this token's deadline domain; inherited by every child token. */
    Ticker ticker() {
        return ticker;
    }

    /** The deadline scheduler paired with this token's clock domain, or null when none was injected. */
    @Nullable
    ScheduledExecutorService timeoutScheduler() {
        return timeoutScheduler;
    }

    /** Whether this token's deadline has elapsed on its own clock; an unbounded token never expires. */
    boolean deadlineExpired() {
        return deadlineNanos <= ticker.read();
    }

    /**
     * Connects this token to submitted work under {@link JoinPolicy#FAIL_FAST} and arms its
     * deadline; see {@link #bind(List, ListenableFuture, ScheduledExecutorService, JoinPolicy)}.
     */
    ListenableFuture<?> bind(
            List<? extends ListenableFuture<?>> futures,
            ListenableFuture<?> submitCanceller,
            ScheduledExecutorService timer) {
        return bind(futures, submitCanceller, timer, JoinPolicy.FAIL_FAST);
    }

    /**
     * Connects this token to submitted work and arms its deadline.
     *
     * <p>After binding, the token classifies itself. Under {@link JoinPolicy#FAIL_FAST} it commits
     * {@code COMPLETED} when every future succeeds, {@code TIMEOUT} when its deadline expires first,
     * and {@code FAIL_FAST} when any future fails or is cancelled. Under {@link
     * JoinPolicy#AWAIT_ALL} a failed or cancelled future commits nothing: the token commits {@code
     * COMPLETED} once every future has settled, whatever each settled as, unless its deadline, an
     * explicit cancellation, or its parent committed first. Every cancelling transition cancels the
     * futures and the submission canceller; cancelling an already-successful future is a no-op, so
     * a late cancel never destroys a recorded result. An already-expired deadline commits {@code
     * TIMEOUT} synchronously and cancels the futures before this method returns, so no submitted
     * task can still enter user code on an expired deadline.
     *
     * <p>The classification callback is registered on the futures after every listener the caller
     * registered before this call, so a caller's settle listeners observe a still-uncommitted token.
     *
     * @param futures task futures whose result types may differ, as with a batch and its combine
     * @param submitCanceller the submission future to cancel with the tasks
     * @param timer fallback scheduler used to detect the deadline when this token's tree carries
     *     no domain scheduler of its own
     * @param joinPolicy when a future's failure or cancellation decides this token
     * @return the aggregate that completes when every submitted future and the submission
     *     canceller are done, so callers tracking completion reuse it instead of building a
     *     second aggregate over the same futures
     */
    ListenableFuture<?> bind(
            List<? extends ListenableFuture<?>> futures,
            ListenableFuture<?> submitCanceller,
            ScheduledExecutorService timer,
            JoinPolicy joinPolicy) {
        boolean failFast = checkNotNull(joinPolicy, "joinPolicy cannot be null") == JoinPolicy.FAIL_FAST;
        /* A deadline action already dispatched when another transition wins still cancels: when the
         * work settled the token future first, it is the only canceller left for the submission
         * handle. */
        return bindOutcome(
                futures, submitCanceller, timer, allFutures -> joinOutcome(futures, allFutures, failFast), () -> true);
    }

    /** Waits for all signals, forwarding cancellation without running an interruptible action. */
    static ListenableFuture<?> allSettled(List<? extends ListenableFuture<?>> futures) {
        return Futures.successfulAsList(outcomeSignals(futures));
    }

    /** Only success versus non-success matters to the token and the combine gate. */
    private static ListenableFuture<?> failFastOutcome(List<? extends ListenableFuture<?>> futures) {
        return Futures.allAsList(outcomeSignals(futures));
    }

    private static List<ListenableFuture<?>> outcomeSignals(List<? extends ListenableFuture<?>> futures) {
        List<ListenableFuture<?>> signals = new ArrayList<>(futures.size());
        for (ListenableFuture<?> future : futures) {
            // Registration on the completion preserves the view's listener order. Keep an
            // independent signal for each aggregate so their cancellation paths stay separate.
            ListenableFuture<?> source = future instanceof Task ? ((Task<?>) future).delegate() : future;
            if (source instanceof FailurePreservingFuture) {
                signals.add(((FailurePreservingFuture<?>) source).outcomeSignal());
            } else {
                // Guava can log Errors and secondary failures during aggregation. Convert
                // failures of ordinary futures to cancellation before the aggregate sees them.
                signals.add(Futures.catchingAsync(
                        future, Throwable.class, ignored -> Futures.immediateCancelledFuture(), directExecutor()));
            }
        }
        return signals;
    }

    /**
     * Builds the join-policy business outcome over {@code futures} and connects its commit: {@code
     * COMPLETED} on success, and under fail-fast {@code FAIL_FAST} plus cancellation on failure.
     */
    private ListenableFuture<?> joinOutcome(
            List<? extends ListenableFuture<?>> futures, ListenableFuture<?> allFutures, boolean failFast) {
        // Fail-fast decides on the first failure or cancellation; await-all only once all settled.
        ListenableFuture<?> businessOutcome = failFast ? failFastOutcome(futures) : allSettled(futures);
        Futures.addCallback(
                businessOutcome,
                new FutureCallback<Object>() {
                    @Override
                    public void onSuccess(@Nullable Object result) {
                        transitionTo(COMPLETED);
                    }

                    @Override
                    public void onFailure(Throwable failure) {
                        /* An await-all aggregate never fails; it is only ever cancelled through the
                         * futureToken bridge, after another transition already committed. */
                        if (failFast) {
                            transitionTo(FAIL_FAST);
                            cancelBoundWork(allFutures);
                        }
                    }
                },
                directExecutor());
        return businessOutcome;
    }

    /**
     * Connects this token to the candidates of a {@link QuorumRace} and arms its deadline.
     *
     * <p>The race is the business outcome, and it commits this token itself, synchronously, before
     * it completes: on its {@code k}th success the token commits {@code QUORUM_REACHED}, and when the
     * race becomes unwinnable it commits {@code FAIL_FAST}. The race then completes, which completes
     * this token's future and cancels child tokens, and only then cancels the futures and the
     * submission canceller, so unfinished candidates are interrupted and attributed from the
     * committed state, and a nested scope inside one already reads its parent's cancellation. The deadline, explicit cancellation, and parent propagation keep their
     * usual transitions; whichever transition commits first decides. An already-expired deadline
     * commits {@code TIMEOUT} before this method returns, as in {@link #bind(List, ListenableFuture,
     * ScheduledExecutorService, JoinPolicy)}.
     *
     * @param futures the candidate views the race listens on, in input order
     * @param submitCanceller the submission future to cancel with the candidates
     * @param timer fallback scheduler for the deadline, as in {@code bind}
     * @param race the race over {@code futures}, created before this call and bound only once
     * @return the aggregate that completes when every candidate and the submission canceller are done
     */
    ListenableFuture<?> bindRace(
            List<? extends ListenableFuture<?>> futures,
            ListenableFuture<?> submitCanceller,
            ScheduledExecutorService timer,
            QuorumRace race) {
        checkNotNull(race, "race cannot be null");
        /* A deadline action that lost the transition never cascades for a race. Every other winner
         * cancels the work itself: a deciding race after notifying child tokens, and cancel() or
         * parent propagation through the race's own cancellation. A losing deadline's cascade could
         * interrupt a loser before a nested scope inside it learns of the decision, and the race's
         * isDone() turns true before the token bridge has notified child tokens. */
        return bindOutcome(
                futures,
                submitCanceller,
                timer,
                allFutures -> {
                    /* The losers are cancelled even when another transition committed first: a
                     * cancel() preempted between its commit and futureToken.cancel would otherwise
                     * find the token future already completed by this race and cancel nothing. */
                    race.commitDecisionWith(won -> {
                        transitionTo(won ? QUORUM_REACHED : FAIL_FAST);
                        return () -> cancelBoundWork(allFutures);
                    });
                    return race;
                },
                () -> false);
    }

    /**
     * The shared body of {@code bind} and {@code bindRace}: arms the deadline and bridges the
     * business outcome into this token's future, after connecting the outcome's own commit.
     *
     * @param connectOutcome receives the aggregate over every bound future and the submission
     *     canceller, registers how the business outcome commits this token, and returns that
     *     outcome; it runs only after the already-expired-deadline check, so an expired bind
     *     connects nothing
     * @param losingTimerCascades whether a deadline action that lost the transition still cancels
     *     the bound work; read when such an action runs
     */
    private ListenableFuture<?> bindOutcome(
            List<? extends ListenableFuture<?>> futures,
            ListenableFuture<?> submitCanceller,
            ScheduledExecutorService timer,
            Function<ListenableFuture<?>, ListenableFuture<?>> connectOutcome,
            BooleanSupplier losingTimerCascades) {
        // Fallback for tokens without a domain scheduler and for a retired one: a retired manual
        // clock can no longer advance, so the caller's timer fires no later than the domain would.
        ScheduledExecutorService deadlineTimer = timeoutScheduler != null ? timeoutScheduler : checkNotNull(timer);
        ListenableFuture<?> allFutures = allSettled(Arrays.asList(allSettled(futures), submitCanceller));
        if (Deadlines.remaining(deadlineNanos, ticker.read()) == 0L) {
            transitionTo(TIMEOUT);
            cancelBoundWork(allFutures);
            futureToken.setException(new TimeoutException());
            return allFutures;
        }
        if (deadlineNanos != Long.MAX_VALUE && state() == RUNNING) {
            Runnable timeoutAction = () -> {
                if (transitionTo(TIMEOUT) || losingTimerCascades.getAsBoolean()) {
                    cancelBoundWork(allFutures);
                }
            };
            long deadlineDelay = Deadlines.remaining(deadlineNanos, ticker.read());
            ScheduledFuture<?> timeoutHandle = scheduleDeadline(deadlineTimer, timer, timeoutAction, deadlineDelay);
            if (timeoutHandle != null) {
                boundDeadline = timeoutHandle;
                futureToken.addListener(this::releaseDeadline, directExecutor());
            }
        }
        futureToken.setFuture(connectOutcome.apply(allFutures));
        return allFutures;
    }

    /**
     * A throwing child can interrupt completion before the deadline listener runs. Failed
     * admission also calls this after cancellation. The handle is published before listener
     * registration and cancel(false) is idempotent if completion races that fallback.
     */
    void releaseDeadline() {
        ScheduledFuture<?> handle = boundDeadline;
        if (handle != null) {
            boundDeadline = null;
            handle.cancel(false);
        }
    }

    /**
     * Schedules the deadline action on the domain scheduler, falling back to the caller's scheduler
     * when the domain scheduler rejects because its owning runtime was already closed (a cancelled
     * ancestor execution can still be running and nesting new work).
     *
     * <p>When both schedulers reject, the outcome depends on the token: a token that concurrently
     * went terminal no longer needs the timer — the cancellation it implies reaches the bound
     * futures through the futureToken/setFuture bridge, so the rejection is absorbed and no handle
     * is returned. A still-RUNNING token rejected by both schedulers cannot have its deadline
     * enforced, so the rejection propagates rather than silently dropping the deadline.
     *
     * @return the scheduled handle, or null when arming was skipped because the token is terminal
     */
    @SuppressWarnings({"ReferenceEquality", "EmptyCatch"})
    private @Nullable ScheduledFuture<?> scheduleDeadline(
            ScheduledExecutorService deadlineTimer,
            ScheduledExecutorService timer,
            Runnable timeoutAction,
            long deadlineDelay) {
        try {
            return deadlineTimer.schedule(timeoutAction, deadlineDelay, TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException domainRetired) {
            if (deadlineTimer != timer) {
                try {
                    return timer.schedule(timeoutAction, deadlineDelay, TimeUnit.NANOSECONDS);
                } catch (RejectedExecutionException bothRetired) {
                }
            }
            if (state() != RUNNING) {
                return null;
            }
            throw domainRetired;
        }
    }

    /**
     * Cancels bound work, interrupting running executions. Every cancellation source interrupts: a
     * deadline, fail-fast, an explicit or request cancellation, and ancestor propagation alike.
     */
    private void cancelBoundWork(ListenableFuture<?> allFutures) {
        allFutures.cancel(true);
    }

    RequestCancellationLink cancelOn(ListenableFuture<?> signal) {
        checkNotNull(signal, "signal cannot be null");
        RequestCancellationLink link = new RequestCancellationLink(this::cancelFromCaller);
        requestCancellationLink = link;
        if (state() != RUNNING) {
            link.sever();
        }
        try {
            signal.addListener(link::sourceCompleted, directExecutor());
        } catch (Throwable failure) {
            link.sever();
            throw failure;
        }
        return link;
    }

    static final class RequestCancellationLink {
        private final AtomicReference<@Nullable Runnable> cancellationAction;

        private RequestCancellationLink(Runnable cancellationAction) {
            this.cancellationAction = new AtomicReference<>(cancellationAction);
        }

        private void sourceCompleted() {
            Runnable action = cancellationAction.get();
            if (action != null) {
                action.run();
            }
        }

        void sever() {
            cancellationAction.set(null);
        }
    }

    /**
     * Cancels this token and its linked work, interrupting running threads.
     *
     * <p>There is no non-interrupting variant: like a deadline or fail-fast, an explicit
     * cancellation interrupts running executions, and the cancellation propagates down the token tree
     * with interruption.
     */
    void cancel() {
        if (transitionTo(CANCELLED)) {
            futureToken.cancel(true);
        }
    }

    /** Cancels this token from a caller-owned request source. */
    void cancelFromCaller() {
        cancelledByCaller = true;
        cancel();
    }

    /** Returns whether this token's own cancellation was requested by its caller. */
    boolean cancelledByCaller() {
        return cancelledByCaller && state() == CANCELLED;
    }

    /**
     * Cancels this token as a timeout without waiting for its own deadline to expire.
     *
     * <p>Intended for {@link TaskGroup}: when a member exceeds its own deadline, the group
     * escalates that timeout onto the group token so the group's completion reason stays {@code
     * TIMEOUT} instead of collapsing into fail-fast.
     */
    void timeoutCancel() {
        if (transitionTo(TIMEOUT)) {
            futureToken.cancel(true);
        }
    }

    /**
     * Cancels this token as a fail-fast cancellation, committing {@code FAIL_FAST} before the
     * cascade runs.
     *
     * <p>Intended for terminal combines under {@link JoinPolicy#AWAIT_ALL}: a group or batch whose
     * members all settled with at least one non-success skips its combine through this path. Every
     * member is already settled, so the cascade reaches only the never-submitted combine, which
     * reads {@code ABORTED_BY_FAIL_FAST}. Member failures keep the bind's own rule and do not use
     * this path.
     */
    void failFastCancel() {
        if (transitionTo(FAIL_FAST)) {
            futureToken.cancel(true);
        }
    }

    /**
     * Returns the current state.
     *
     * @return the current state
     */
    State state() {
        return verifyNotNull(state.get());
    }

    /**
     * Returns the terminal state that originated the cancellation, following propagation links.
     *
     * <p>When this token was cancelled by its parent, its own state is {@code PROPAGATED_CANCELLED}
     * and carries no reason; this method walks the parent chain to the first token whose terminal
     * state is not {@code PROPAGATED_CANCELLED} and returns that originating state. A token that
     * reached its terminal state on its own (or is still running) simply reports {@link #state()}.
     * The walk is safe at any moment: a token only transitions to {@code PROPAGATED_CANCELLED}
     * after its parent committed a terminal state, and terminal states never change afterward.
     *
     * @return the originating terminal state, or the current state when nothing propagated
     */
    State originState() {
        CancellationToken token = this;
        State s = token.state();
        while (s == PROPAGATED_CANCELLED && token.parent != null) {
            token = token.parent;
            s = token.state();
        }
        return s;
    }

    /**
     * Returns the originating state of the nearest ancestor that has committed a cancellation, or
     * {@code null} when no ancestor has. An ancestor commits before it cancels its bound work and
     * before its completion propagates to this token, so during that gap this token still reads
     * {@code RUNNING} while an ancestor has already decided.
     *
     * @return the nearest committed ancestor's {@link #originState()}, or {@code null}
     */
    @Nullable
    State ancestorCancellation() {
        for (CancellationToken ancestor = parent; ancestor != null; ancestor = ancestor.parent) {
            if (ancestor.state().shouldInterruptCurrentThread()) {
                return ancestor.originState();
            }
        }
        return null;
    }

    /**
     * Commits {@code PROPAGATED_CANCELLED} when an ancestor has already committed a cancellation
     * whose propagation has not reached this token yet, then cancels this token's future as that
     * propagation would. Racing the propagation is harmless: the first transition wins.
     *
     * <p>Used by the {@link Checkpoints} deadline backstop so that an expired deadline does not
     * record {@code TIMEOUT} over a decision an ancestor already made.
     *
     * @return {@code true} if this token read {@code RUNNING} and an ancestor's committed
     *     cancellation was then observed; this token is then no longer {@code RUNNING}, whether this
     *     call or another transition won
     */
    boolean commitAncestorCancellation() {
        if (state() != RUNNING || ancestorCancellation() == null) {
            return false;
        }
        if (transitionTo(PROPAGATED_CANCELLED)) {
            futureToken.cancel(true);
        }
        return true;
    }

    /**
     * Registers a callback invoked synchronously right after a terminal transition commits and
     * before the associated cancellation actions run.
     *
     * <p>Two users: {@link TaskGroup} listens on a member token so a member timeout escalates to
     * the group before cascade cancellation runs, and {@link CancellationHooks} listens on an
     * execution's token to fire its {@link Checkpoints} hooks. A listener whose registration
     * completes after the commit's notification began is not invoked, so a caller that must not
     * miss the commit re-reads {@link #state()} after registering. Listener failures are logged and
     * swallowed; they must not break cancellation.
     */
    void addStateListener(Consumer<State> listener) {
        stateListeners.add(Objects.requireNonNull(listener, "listener cannot be null"));
    }

    /** Removes a listener added by {@link #addStateListener}; removing an absent listener does nothing. */
    void removeStateListener(Consumer<State> listener) {
        stateListeners.remove(listener);
    }

    /** Test probe: the number of registered state listeners, to check that hooks do not leak. */
    @VisibleForTesting
    int stateListenerCount() {
        return stateListeners.size();
    }

    /** Commits a terminal transition from {@code RUNNING}, notifying state listeners when it wins. */
    private boolean transitionTo(State terminal) {
        if (!state.compareAndSet(RUNNING, terminal)) {
            return false;
        }
        ParentCancellationLink link = parentCancellationLink;
        if (link != null) {
            link.releaseChild();
        }
        RequestCancellationLink cancellation = requestCancellationLink;
        if (cancellation != null) {
            cancellation.sever();
            requestCancellationLink = null;
        }
        notifyStateListeners(terminal);
        return true;
    }

    private void notifyStateListeners(State newState) {
        for (Consumer<State> listener : stateListeners) {
            try {
                listener.accept(newState);
            } catch (Throwable failure) {
                try {
                    LOGGER.warn("CancellationToken state listener failed", failure);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * The parent side of a parent→child cancellation link.
     *
     * <p>The parent's completion listener reaches the child only through this holder. {@link
     * #parentFinished()} runs when the parent's future completes; it propagates the cancellation
     * only while the child is still running. {@link CancellationToken#transitionTo} releases this
     * link's child reference when the child commits any terminal state, so a completed child token —
     * including the business results carried by its {@code futureToken} — stays collectable instead
     * of being pinned by the parent's pending listener list for the parent's whole lifetime.
     */
    private static final class ParentCancellationLink {

        private final CancellationToken parent;
        private @Nullable CancellationToken child;

        ParentCancellationLink(CancellationToken parent, CancellationToken child) {
            this.parent = parent;
            this.child = child;
        }

        void parentFinished() {
            CancellationToken linked = child;
            if (linked == null || !parent.state().shouldInterruptCurrentThread()) {
                return;
            }
            if (linked.transitionTo(PROPAGATED_CANCELLED)) {
                linked.futureToken.cancel(true);
            }
        }

        /** Drops the child reference; called exactly once by the child's own terminal transition. */
        void releaseChild() {
            child = null;
        }
    }

    /** Lifecycle state of a {@link CancellationToken}. */
    enum State {

        /** The task is running. */
        RUNNING,
        /**
         * Every bound future settled without a cancelling transition. Under {@link
         * JoinPolicy#AWAIT_ALL} some of them may have failed or been cancelled; their own results
         * record that.
         */
        COMPLETED,
        /**
         * A sibling task failed, triggering fail-fast cancellation; for a {@link QuorumRace}, the
         * race became unwinnable.
         */
        FAIL_FAST,
        /**
         * A {@link QuorumRace} accepted its {@code k}th success. The scope succeeded, yet the
         * unfinished candidates and nested scopes are cancelled and interrupted.
         */
        QUORUM_REACHED,
        /** The task timed out. */
        TIMEOUT,
        /** The token was explicitly cancelled. */
        CANCELLED,
        /** The parent token was cancelled. */
        PROPAGATED_CANCELLED;

        /** Returns whether this state requires interruption. */
        boolean shouldInterruptCurrentThread() {
            return this != RUNNING && this != COMPLETED;
        }
    }
}
