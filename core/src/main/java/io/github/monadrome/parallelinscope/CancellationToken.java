package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Verify.verifyNotNull;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static io.github.monadrome.parallelinscope.CancellationToken.State.CANCELLED;
import static io.github.monadrome.parallelinscope.CancellationToken.State.COMPLETED;
import static io.github.monadrome.parallelinscope.CancellationToken.State.FAIL_FAST;
import static io.github.monadrome.parallelinscope.CancellationToken.State.PROPAGATED_CANCELLED;
import static io.github.monadrome.parallelinscope.CancellationToken.State.RUNNING;
import static io.github.monadrome.parallelinscope.CancellationToken.State.TIMEOUT;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Ticker;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicReference;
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
 * child task groups. A completed parent can leave live children. Their effective deadline is the minimum
 * of the requested deadline and the parent's. Before submission the strategy calls {@link #bindOutcome} to connect
 * its decision to this cancellation signal and enforce the deadline.
 */
final class CancellationToken extends CancellationTarget {

    private static final Logger LOGGER = LoggerFactory.getLogger(CancellationToken.class);

    private final SettableFuture<Object> futureToken = SettableFuture.create();
    private final AtomicReference<State> state = new AtomicReference<>(RUNNING);
    private final @Nullable CancellationToken parent;
    private final List<Consumer<State>> stateListeners = new CopyOnWriteArrayList<>();
    private final Set<CancellationToken> children = ConcurrentHashMap.newKeySet();

    private enum Delivery {
        PENDING,
        CLAIMED,
        DRAINABLE,
        FINISHED
    }

    private final AtomicReference<Delivery> delivery = new AtomicReference<>(Delivery.PENDING);
    private volatile @Nullable ListenableFuture<?> boundWork;
    // Only the binding canceller writes this. A callback may use it only on that same thread.
    private volatile @Nullable DeliveryErrors bindingErrors;
    private volatile boolean escalateMemberTimeout;
    private volatile @Nullable RequestCancellationLink requestCancellationLink;
    private volatile boolean cancelledByCaller;
    private final Deadline deadline;

    /**
     * Creates a token linked to a parent, or a root token if {@code parent} is {@code null}.
     *
     * <p>This constructor is the single parent-propagation mechanism: when the parent's work is
     * cancelled, timed out, or fail-fast-cancelled, this token transitions to {@code
     * PROPAGATED_CANCELLED} and cancels its linked future, interrupting running work like every
     * other cancellation. No additional wiring in {@link #bindOutcome} or the caller is needed.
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
        this(
                parent,
                parent == null
                        ? new Deadline(deadlineNanos, checkNotNull(ticker, "ticker cannot be null"), timeoutScheduler)
                        : parent.deadline.cappedAt(deadlineNanos));
    }

    private CancellationToken(@Nullable CancellationToken parent, Deadline deadline) {
        this.parent = parent;
        this.deadline = deadline;
        if (parent != null) {
            parent.children.add(this);
            // Link before checking state. A broadcaster that missed the insertion has
            // already published its decision. A concurrent visit and this recheck may
            // both confirm it, but only one can claim delivery.
            if (parent.state() == COMPLETED) {
                parent.children.remove(this);
            } else if (parent.state().shouldInterruptCurrentThread()) {
                confirmCancellation();
                deliverCancellation();
            }
        }
    }

    /** An empty nested group reports the effective cutoff without registering for cancellation. */
    CancellationToken emptyGroupToken(long requested) {
        return new CancellationToken(null, deadline.cappedAt(requested));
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
        return deadline.due;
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
        return Duration.ofNanos(deadline.remaining());
    }

    /** Bound an adapter call without losing an observed expiry during the call. */
    long remainingForWaitNanos() {
        return deadline.remainingForWait();
    }

    /** The monotonic clock of this token's deadline domain; inherited by every child token. */
    Ticker ticker() {
        return deadline.ticker;
    }

    /** The deadline scheduler paired with this token's clock domain, or null when none was injected. */
    @Nullable
    ScheduledExecutorService timeoutScheduler() {
        return deadline.scheduler;
    }

    /** Whether this token's deadline has elapsed on its own clock; an unbounded token never expires. */
    boolean deadlineExpired() {
        return deadline.elapsed();
    }

    /** A binding may compete with cancellation only through this token's single transition. */
    @FunctionalInterface
    interface Commit {
        /** A deciding callback owns delivery errors through publication and its own drain. */
        boolean tryCommit(State terminal, @Nullable DeliveryErrors owner);

        default void tryCommit(State terminal) {
            tryCommit(terminal, null);
        }
    }

    /**
     * Arm the deadline before connecting the strategy to the cancellation bridge. An expired
     * deadline cancels all work without connecting. An ordinary join can complete
     * its business outcome before the deadline stops a pending submission.
     */
    ListenableFuture<?> bindOutcome(
            ListenableFuture<?> allFutures,
            ScheduledExecutorService timer,
            Function<Commit, ListenableFuture<?>> connectOutcome) {
        if (state() == COMPLETED) {
            return allFutures;
        }
        boundWork = allFutures;
        if (deadlineExpired() || !deadline.register(this, checkNotNull(timer))) {
            confirmDeadline();
            if (state() == TIMEOUT) {
                deliverExpiry(Collections.singletonList(this));
            }
            allFutures.cancel(true);
            retireIfSettled();
            return allFutures;
        }
        // Business completion and submission can arrive in either order. The last one
        // retires the registration, unless a checkpoint still needs the alarm to deliver.
        allFutures.addListener(this::retireIfSettled, FailurePreservingFuture.DIRECT_LISTENER);
        ListenableFuture<?> outcome = connectOutcome.apply(this::transitionTo);
        try {
            futureToken.setFuture(outcome);
        } catch (Throwable failure) {
            // A pre-cancelled bridge immediately cancels the outcome inside setFuture.
            ParRuntime.cleanupAfterFailure(() -> drain(allFutures));
            throw failure;
        }
        // The canceller may have missed boundWork and still be returning from cancelBinding.
        // The bridge covers the members, but an await-all join can still owe its submission.
        if (futureToken.isCancelled()) {
            drain(allFutures);
        }
        return allFutures;
    }

    /** A descendant may refuse interruption after this decision has already won. */
    void decide(Commit commit, State decision, @Nullable Runnable publish, ListenableFuture<?> work) {
        // Cancelling the bridge can synchronously enter a losing fail-fast callback.
        // A concurrent decision must still drain and report on its own thread.
        DeliveryErrors active = bindingErrors;
        DeliveryErrors errors =
                active != null && active.owner == Thread.currentThread() ? active : new DeliveryErrors();
        errors.attempt(this, () -> commit.tryCommit(decision, errors));
        if (publish != null) {
            errors.attempt(this, publish);
        }
        errors.attempt(this, () -> drain(work, errors));
        if (errors != active) {
            errors.rethrow();
        }
    }

    /** Keep refusals separate until the caller has applied its runtime exception policy. */
    @Nullable
    List<Throwable> cancelAll(List<? extends ListenableFuture<?>> inputs, boolean interrupt) {
        List<Throwable> failures = null;
        for (ListenableFuture<?> input : inputs) {
            try {
                input.cancel(interrupt);
            } catch (Throwable failure) {
                rememberCancellationFailure();
                if (failures == null) {
                    failures = new ArrayList<>();
                }
                failures.add(failure);
            }
        }
        return failures;
    }

    private void retireIfSettled() {
        ListenableFuture<?> work = boundWork;
        if (work == null) {
            return;
        }
        if (state() == COMPLETED) {
            // A tighter member has no separate submission. Its completion observer can run
            // before the singleton aggregate has observed the same settlement.
            if (!escalateMemberTimeout && !work.isDone()) {
                return;
            }
            if (parent != null) {
                parent.children.remove(this);
            }
            severRequest();
            // The group still needs the member's outcome even if timer cleanup fails.
            try {
                releaseDeadline();
            } catch (Throwable failure) {
                listenerFailed(failure);
            }
        } else if (delivery.get() == Delivery.FINISHED && work.isDone()) {
            runListener(this::releaseDeadline);
        }
    }

    /** Admission recovery can retire a binding even if a cancellation callback threw. */
    void releaseDeadline() {
        boundWork = null;
        try {
            deadline.unregister(this);
        } catch (Throwable failure) {
            rememberCancellationFailure();
            throw failure;
        }
    }

    /**
     * Cancels the aggregate, including outstanding submission, with interruption once
     * the listener pass finishes. A losing join leaves earlier cancellation to the
     * broadcaster so a task cannot disarm a live abort by exiting on interruption.
     */
    private void drain(ListenableFuture<?> allFutures) {
        DeliveryErrors errors = new DeliveryErrors();
        drain(allFutures, errors);
        errors.rethrow();
    }

    private void drain(ListenableFuture<?> allFutures, DeliveryErrors errors) {
        Delivery phase = delivery.get();
        if (phase == Delivery.DRAINABLE || phase == Delivery.FINISHED || state() == COMPLETED) {
            ScopeJoin.cancelWork(allFutures, errors);
        }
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
        if (!transitionTo(CANCELLED)) {
            cancelPendingSubmission();
        }
    }

    /** Deliver a cancellation confirmed at a checkpoint if the alarm has yet to claim this scope. */
    void deliverPendingOnClose() {
        State committed = state();
        if (committed == TIMEOUT || committed == PROPAGATED_CANCELLED) {
            deliverCancellation();
        }
    }

    /** A completed scope can still owe its final submission signal. */
    private void cancelPendingSubmission() {
        DeliveryErrors errors = new DeliveryErrors();
        cancelPendingSubmission(errors);
        errors.rethrow();
    }

    private void cancelPendingSubmission(DeliveryErrors errors) {
        ListenableFuture<?> work = boundWork;
        if (work != null && state() == COMPLETED) {
            errors.attempt(this, () -> ScopeJoin.cancelWork(work, errors));
            // A failing cancellation can skip the aggregate's completion listener.
            errors.attempt(this, this::retireIfSettled);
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

    /** Forces a local timeout in tests that do not drive a scheduler. */
    @VisibleForTesting
    void timeoutCancel() {
        transitionTo(TIMEOUT);
    }

    /**
     * Cancels this token as a fail-fast cancellation, committing {@code FAIL_FAST} before the
     * cascade runs.
     *
     * <p>Intended for terminal combines under {@link JoinPolicy#AWAIT_ALL}: a group or batch whose
     * members all settled with at least one non-success skips its combine through this path. Every
     * member is already settled, so the cascade reaches only the never-submitted combine, which
     * reads {@code ABORTED_BY_FAIL_FAST}. A final refill can still owe its submission signal.
     */
    void failFastCancel() {
        if (publish(FAIL_FAST)) {
            // No deciding callback will drain a skipped combine. Its owner must finish
            // both handles even if a still-running descendant refuses interruption.
            DeliveryErrors errors = new DeliveryErrors();
            errors.attempt(this, () -> deliverCancellation(errors));
            cancelBinding(errors);
            errors.rethrow();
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
        return origin().state();
    }

    private CancellationToken origin() {
        CancellationToken token = this;
        while (token.state() == PROPAGATED_CANCELLED && token.parent != null) {
            token = token.parent;
        }
        return token;
    }

    /** Only a strictly tighter group member escalates its own deadline. */
    void escalateTimeoutToGroup() {
        escalateMemberTimeout = true;
    }

    /** The member's deadline ends on settlement. The group applies its policy to the frozen result. */
    void memberSettled() {
        if (!escalateMemberTimeout) {
            return;
        }
        transitionTo(COMPLETED);
        // The timer can pause between publishing TIMEOUT and reporting it to the group.
        confirmEscalation();
    }

    private void confirmEscalation() {
        if (escalateMemberTimeout && state() == TIMEOUT && parent != null) {
            parent.publish(TIMEOUT);
        }
    }

    /** Find the first decision on this path. Completion cuts off older ancestors. */
    private CancellationToken decision() {
        CancellationToken node = this;
        while (node.state() == RUNNING && node.parent != null) {
            node = node.parent;
        }
        return node;
    }

    /** Confirm already published cancellation only. No clock read, callback or future action. */
    @SuppressWarnings("ReferenceEquality")
    boolean confirmCancellation() {
        CancellationToken decided = decision();
        if (!decided.state().shouldInterruptCurrentThread()) {
            return false;
        }
        decided.confirmEscalation();
        if (decided != this) {
            ArrayDeque<CancellationToken> path = new ArrayDeque<>();
            for (CancellationToken node = this; node != decided; node = verifyNotNull(node.parent)) {
                path.push(node);
            }
            while (!path.isEmpty()) {
                CancellationToken child = path.pop();
                child.publish(PROPAGATED_CANCELLED);
                if (!child.state().shouldInterruptCurrentThread()) {
                    return false;
                }
                child.confirmEscalation();
            }
        }
        return true;
    }

    /** Confirm the shared decision without running callbacks or claiming delivery. */
    @SuppressWarnings("ReferenceEquality")
    void confirmDeadline() {
        deadline.confirm();
        while (!confirmCancellation() && state() != COMPLETED) {
            CancellationToken owner = this;
            while (owner.parent != null && owner.parent.deadline == deadline && owner.parent.state() != COMPLETED) {
                owner = owner.parent;
            }
            owner.publish(TIMEOUT);
            // A concurrent completion can move the boundary. Retry from the live child.
        }
    }

    /** Publish the entire registration snapshot before invoking even the first user callback. */
    static void deliverExpiry(List<CancellationToken> participants) {
        List<CancellationToken> affected = new ArrayList<>();
        List<CancellationToken> roots = new ArrayList<>();
        for (CancellationToken token : participants) {
            token.confirmDeadline();
            CancellationToken root = token.expiryNotificationRoot();
            if (root != null && root.claimBranch(affected)) {
                roots.add(root);
            }
        }
        // Publish the entire snapshot before any registered action can run.
        for (CancellationToken root : roots) {
            root.firePendingAborts();
        }
        DeliveryErrors errors = new DeliveryErrors();
        deliver(affected, participants, errors);
        errors.rethrow();
    }

    /** Select the owner of timeout delivery, or leave it to a competing cancellation. */
    private @Nullable CancellationToken expiryNotificationRoot() {
        CancellationToken source = origin();
        if (source.state() != TIMEOUT) {
            return null;
        }
        CancellationToken group = source.parent;
        if (source.escalateMemberTimeout && group != null && group.state().shouldInterruptCurrentThread()) {
            // The group also owns this member's future. Only one traversal may
            // notify its hooks and then interrupt it, even if another cause won.
            return group.state() == TIMEOUT ? group : null;
        }
        return source;
    }

    /** Rollback can remove the last alarm before it delivers a checkpoint's decision. */
    void cancelForStartupFailure() {
        if (!confirmCancellation()) {
            publish(CANCELLED);
        }
        // A competing publisher can stop between its decision and the listener pass.
        if (state() == COMPLETED) {
            cancelPendingSubmission();
        } else {
            deliverCancellation();
            if (delivery.get() == Delivery.CLAIMED) {
                firePendingAborts();
            }
        }
    }

    /**
     * An enclosing wait window can interrupt an inline child during listener notification.
     * Reach all armed resource aborts first, including on independently cancelling branches.
     * Each abort has its own claim. Leave wait windows and other listeners to their owner.
     */
    private void firePendingAborts() {
        List<CancellationToken> affected = new ArrayList<>();
        collectBranches(affected, BranchPass.FIND_ABORTS);
        for (CancellationToken node : affected) {
            for (Consumer<State> listener : node.stateListeners) {
                if (listener instanceof CancellationHooks) {
                    ((CancellationHooks) listener).firePendingAborts();
                }
            }
        }
    }

    /**
     * Adds a synchronous listener for terminal delivery. A listener registered during
     * or after notification can miss it. Callers needing immediate cancellation must
     * recheck the path after registration. Listener failures are logged and isolated.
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

    @VisibleForTesting
    int linkedChildCount() {
        return children.size();
    }

    /** State publication must never depend on an action supplied by another execution. */
    private boolean publish(State terminal) {
        if (!state.compareAndSet(RUNNING, terminal)) {
            return false;
        }
        // Keep both cancellation inputs until the last submission settles.
        if (terminal == COMPLETED) {
            return true;
        }
        // A local decision still owes its aborts. Keep the link until the listener pass
        // so an enclosing cancellation can protect a worker shared by inline executions.
        severRequest();
        return true;
    }

    private void severRequest() {
        RequestCancellationLink cancellation = requestCancellationLink;
        if (cancellation != null) {
            cancellation.sever();
            requestCancellationLink = null;
        }
    }

    private boolean transitionTo(State terminal) {
        return transitionTo(terminal, null);
    }

    private boolean transitionTo(State terminal, @Nullable DeliveryErrors owner) {
        if (!publish(terminal)) {
            return false;
        }
        if (terminal == COMPLETED) {
            children.clear();
            notifyStateListeners(terminal);
            retireIfSettled();
        } else if (owner == null) {
            deliverCancellation();
        } else {
            deliverCancellation(owner);
        }
        return true;
    }

    private void deliverCancellation() {
        DeliveryErrors errors = new DeliveryErrors();
        deliverCancellation(errors);
        errors.rethrow();
    }

    private void deliverCancellation(DeliveryErrors errors) {
        List<CancellationToken> affected = new ArrayList<>();
        if (claimBranch(affected)) {
            firePendingAborts();
            deliver(affected, Collections.emptyList(), errors);
        }
    }

    /** Reserve ordinary notification once. A competing rollback can still reach armed aborts. */
    private boolean claimBranch(List<CancellationToken> affected) {
        if (!delivery.compareAndSet(Delivery.PENDING, Delivery.CLAIMED)) {
            return false;
        }
        collectBranches(affected, BranchPass.CLAIM_NOTIFICATIONS);
        return true;
    }

    /** Both passes publish the same decisions. Only the notification pass takes ownership. */
    private enum BranchPass {
        FIND_ABORTS,
        CLAIM_NOTIFICATIONS;

        /** The notification pass claims each included child. The abort pass leaves ownership intact. */
        boolean include(CancellationToken child, State decision) {
            if (this == FIND_ABORTS) {
                // Even a deciding join can share a worker with an enclosing wait window.
                return decision.shouldInterruptCurrentThread();
            }
            return decision.broadcasterCancelsBinding()
                    && child.delivery.compareAndSet(Delivery.PENDING, Delivery.CLAIMED);
        }
    }

    /** Append only this root's branch. An expiry snapshot can already contain other roots. */
    private void collectBranches(List<CancellationToken> affected, BranchPass pass) {
        int start = affected.size();
        affected.add(this);
        for (int i = start; i < affected.size(); i++) {
            CancellationToken node = affected.get(i);
            for (CancellationToken child : node.children) {
                child.publish(PROPAGATED_CANCELLED);
                State decision = child.state();
                if (pass.include(child, decision)) {
                    affected.add(child);
                }
            }
        }
    }

    private static void deliver(
            List<CancellationToken> affected, List<CancellationToken> expiring, DeliveryErrors errors) {
        // A competing join must not interrupt a task whose exit would disarm a live abort.
        for (CancellationToken node : affected) {
            node.notifyStateListeners(node.state());
        }
        for (int i = affected.size() - 1; i >= 0; i--) {
            affected.get(i).finishDelivery(errors);
        }
        for (CancellationToken token : expiring) {
            token.cancelPendingSubmission(errors);
        }
    }

    private void finishDelivery(DeliveryErrors errors) {
        if (parent != null) {
            parent.children.remove(this);
        }
        // Completion cuts off propagation to descendants. Its own final handoff
        // can still need a cancellation after all live aborts have been notified.
        for (CancellationToken child : children) {
            child.cancelPendingSubmission(errors);
        }
        children.clear();
        delivery.set(Delivery.DRAINABLE);
        if (state().broadcasterCancelsBinding()) {
            cancelBinding(errors);
        }
        delivery.set(Delivery.FINISHED);
        errors.attempt(this, this::retireIfSettled);
    }

    /** A settled business bridge no longer forwards cancellation to a pending refill. */
    private void cancelBinding(DeliveryErrors errors) {
        bindingErrors = errors;
        try {
            errors.attempt(this, () -> ScopeJoin.cancelRace(boundWork, errors));
            errors.attempt(this, () -> futureToken.cancel(true));
            ListenableFuture<?> work = boundWork;
            if (work != null) {
                errors.attempt(this, () -> ScopeJoin.cancelWork(work, errors));
            }
        } finally {
            bindingErrors = null;
        }
    }

    /** Only the delivering thread selects and rethrows the first escaping failure. */
    static final class DeliveryErrors {
        private final Thread owner = Thread.currentThread();
        private @Nullable Throwable first;

        void attempt(CancellationToken token, Runnable action) {
            try {
                action.run();
            } catch (Throwable failure) {
                fromListener(token, failure);
            }
        }

        /** Isolate each runtime refusal before selecting the first failure to rethrow. */
        void fromListener(CancellationToken token, Throwable failure) {
            if (failure instanceof RuntimeException) {
                token.listenerFailed(failure);
            } else {
                token.rememberCancellationFailure();
                record(failure);
            }
        }

        void record(Throwable failure) {
            if (first == null) {
                first = failure;
            } else {
                warnFailure(LOGGER, "Additional cancellation failure of type", failure);
            }
        }

        void rethrow() {
            if (first != null) {
                rethrowCancellationFailure(first);
            }
        }
    }

    @Override
    @Nullable
    CancellationToken cancellationParent() {
        return parent;
    }

    private void notifyStateListeners(State newState) {
        for (Consumer<State> listener : stateListeners) {
            try {
                listener.accept(newState);
            } catch (Throwable failure) {
                listenerFailed(failure);
            }
        }
    }

    /** Keep a broken listener from cutting off the remaining branches or cleanup metrics. */
    private void runListener(Runnable listener) {
        try {
            listener.run();
        } catch (RuntimeException failure) {
            listenerFailed(failure);
        }
    }

    private void listenerFailed(Throwable failure) {
        rememberCancellationFailure();
        warnFailure(LOGGER, "CancellationToken state listener failed with", failure);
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
         * A sibling task failed, triggering fail-fast cancellation; for a race, the
         * race became unwinnable.
         */
        FAIL_FAST,
        /**
         * A race accepted its {@code k}th success. The scope succeeded, yet the
         * unfinished candidates and nested scopes are cancelled and interrupted.
         */
        QUORUM_REACHED,
        /** The task timed out. */
        TIMEOUT,
        /** The token was explicitly cancelled. */
        CANCELLED,
        /** The parent token was cancelled. */
        PROPAGATED_CANCELLED;

        /** A fail-fast join or deciding race must publish its own result before draining work. */
        boolean broadcasterCancelsBinding() {
            return this == PROPAGATED_CANCELLED || this == TIMEOUT || this == CANCELLED;
        }

        /** Returns whether this state requires interruption. */
        boolean shouldInterruptCurrentThread() {
            return this != RUNNING && this != COMPLETED;
        }
    }
}
