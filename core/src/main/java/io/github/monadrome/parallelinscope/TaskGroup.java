package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Supplier;
import com.google.common.base.Suppliers;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Iterables;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Running scope of one submitted task group: a fixed, heterogeneous set of named tasks admitted at
 * one boundary.
 *
 * <p>A group is declared and submitted in one fluent chain — {@link ParRuntime#group(String,
 * Duration)} or {@link ParRuntime#groupInheriting(String)}, then {@link GroupStart#par}, then
 * {@link GroupStep#runAll()} — the internal running object holds the complete member registry:
 * futures are looked up by declaration position ({@link #futureAt(int)}), by name ({@link
 * #futureOf(String)}), or as the whole named map ({@link #members()}).
 *
 * <p>The type parameter describes the terminal combine's declared result type, or {@code Void} when
 * the group declares no combine. Successful member values are published as a keyed {@link
 * GroupValues} snapshot in declaration order.
 *
 * <p>A group may declare one terminal combine: a real scoped task that depends on every member. Its
 * execution context and TTL snapshot are prepared at submission like a member's, but it is
 * submitted to its own {@code Par} only after all members succeed, and the group completes only
 * when its future is terminal. Its execution receives the assembled member values as {@link GroupValues}; its own
 * value is reached through {@link #terminalFuture()} and is not a slot in {@link GroupValues}.
 *
 * <p>Cancellation is fully structured: under {@link JoinPolicy#FAIL_FAST} a member failure or a
 * direct member cancellation cancels every unfinished member; under either policy the group
 * deadline, any single member deadline, or a caller or parent cancellation does. Outcomes preserve
 * whether work failed, timed out, or was cancelled; the frozen group result is authoritative after
 * convergence.
 */
final class TaskGroup<R> implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(TaskGroup.class);

    /** Null-object submission canceller: group members carry no submission pipeline to stop. */
    private static final ListenableFuture<@Nullable Void> NO_SUBMISSION = Futures.immediateVoidFuture();

    /** Process-local group identities: diagnostics only, never persisted. */
    private static final AtomicLong GROUP_SEQUENCE = new AtomicLong();

    private final TaskId.GroupRun groupId = TaskId.group(String.valueOf(GROUP_SEQUENCE.incrementAndGet()));
    private final String groupName;
    private final long startTimeNanos;
    private final long deadlineNanos;

    /**
     * The running members in declaration order. Published complete before any
     * executor is called, so lookups never observe a half-registered group.
     */
    private final ImmutableList<MemberState> memberStates;

    private final ImmutableList<MemberState> membersAndTerminal;

    private final MemberIndex memberIndex;
    private final @Nullable MemberState terminal;
    private final SettableFuture<TaskGroupReport> completion = SettableFuture.create();

    /**
     * The aggregated member values, published at convergence for a fully successful group.
     *
     * <p>Never left pending: a non-successful group completes it exceptionally or cancels it, so a
     * caller that waits on it is never stranded by a failure it cannot observe.
     */
    private final SettableFuture<GroupValues> values = SettableFuture.create();

    private final Supplier<ListenableFuture<GroupValues>> valuesView =
            Suppliers.memoize(() -> TaskObservation.readOnly(values));
    private final Supplier<TaskFuture<TaskGroupReport>> convergenceView;
    private final CancellationToken groupToken;
    private final ExecutionExitTracker executionExit;
    private final @Nullable Duration closeGrace;
    private final BindingLifetime bindingLifetime;

    /** Convergence barrier: incremented exactly once per completed task (member or combine). */
    private final AtomicInteger completedTasks = new AtomicInteger();

    /** Members (never the terminal combine) that completed successfully; the combine join test. */
    private final AtomicInteger memberSuccesses = new AtomicInteger();

    /** Members (never the terminal combine) that settled, whatever as; the await-all combine skip test. */
    private final AtomicInteger settledMembers = new AtomicInteger();

    /** When this group decides its outcome. */
    private final JoinPolicy joinPolicy;

    /** One-shot guard that keeps the terminal combine from being submitted twice. */
    private final AtomicBoolean terminalSubmitted = new AtomicBoolean();

    /** How many tasks the convergence barrier waits for: members plus an optional combine. */
    private final int totalTasks;

    TaskGroup(
            String groupName,
            long startTimeNanos,
            long deadlineNanos,
            CancellationToken groupToken,
            MemberIndex memberIndex,
            @Nullable MemberState terminal,
            ExecutionExitTracker executionExit,
            @Nullable Duration closeGrace,
            JoinPolicy joinPolicy,
            BindingLifetime bindingLifetime) {
        this.bindingLifetime = bindingLifetime;
        this.groupName = groupName;
        this.joinPolicy = joinPolicy;
        this.startTimeNanos = startTimeNanos;
        this.deadlineNanos = deadlineNanos;
        this.groupToken = groupToken;
        this.executionExit = executionExit;
        this.closeGrace = closeGrace;
        this.memberIndex = memberIndex;
        this.memberStates = memberIndex.ordered;
        this.terminal = terminal;
        this.membersAndTerminal = terminal == null
                ? memberStates
                : ImmutableList.<MemberState>builder()
                        .addAll(memberStates)
                        .add(terminal)
                        .build();
        this.totalTasks = this.membersAndTerminal.size();
        this.convergenceView = Suppliers.memoize(() -> reportView(groupName, groupToken, completion));
    }

    /** Reserve the complete dependency set and execution tracker before the first bind. */
    void register(ParRuntime env, @Nullable MultiTaskContext structuralParent) {
        if (structuralParent != null) {
            env.executorDependencies().record(structuralParent.executor(), membersAndTerminal.size(), this::targetAt);
        }
        List<ListenableFuture<?>> retained = new ArrayList<>(members().values());
        if (terminal != null) {
            retained.add(terminal.future);
        }
        env.trackAdmission(retained, executionExit);
    }

    public TaskId.GroupRun groupId() {
        return groupId;
    }

    public String groupName() {
        return groupName;
    }

    /**
     * The aggregated member values of a fully successful group, in declaration order.
     *
     * <p>Completes exactly when the group converges, and always before {@link #convergenceFuture()}
     * does: a done convergence future implies a done values future. It never carries partial values
     * and never stays pending on a failed group —
     *
     * <ul>
     *   <li>every member and the declared terminal combine succeeded: completes normally with the
     *       group's {@link GroupValues};
     *   <li>a member or the terminal recorded a failure: fails with that failure as the cause, so
     *       {@code get()} throws {@link ExecutionException};
     *   <li>the group was cancelled, a member was cancelled directly, or the group or a member
     *       deadline expired with no recorded failure: is cancelled, so {@code get()} throws {@link
     *       CancellationException}.
     * </ul>
     *
     * <p>It is an aggregate, not a task: it has no execution context, no attribution, and no
     * observation snapshot of its own. Per-member outcomes stay in {@link #convergenceFuture()}'s
     * {@link TaskGroupReport}.
     *
     * <p>Listeners run on the thread that converges the group, and that thread publishes {@link
     * #convergenceFuture()} only after this future's listeners have returned. A listener that blocks
     * waiting for the convergence future — or for anything else only that thread can produce —
     * therefore deadlocks the group. Register such a listener with an asynchronous executor, or
     * wait on the convergence future from the thread that submitted the group.
     */
    public ListenableFuture<GroupValues> valuesFuture() {
        return com.google.common.base.Verify.verifyNotNull(valuesView.get());
    }

    /**
     * The report future for this group's convergence. It completes after every member and the
     * optional terminal combine have a final outcome and after {@link #valuesFuture()} has been
     * published; it returns a {@link TaskGroupReport} rather than failing or being cancelled.
     * The report is an observation of the run and does not imply that user code has exited; use
     * {@link TaskGroupResult#executionExitConfirmed()} on the frozen result for that guarantee.
     *
     * @return the report future, which is terminal only when the group has converged
     */
    public TaskFuture<TaskGroupReport> convergenceFuture() {
        return com.google.common.base.Verify.verifyNotNull(convergenceView.get());
    }

    /**
     * Waits for this group to converge and freezes its result; the synchronous {@code runAll} paths
     * call it on the submitting thread.
     *
     * <p>Waits uninterruptibly for the completion report, then for the execution-exit signal and
     * every member and combine observation under one shared close-grace budget; an interrupt
     * arriving during either wait is restored on return and does not cancel the group. Members whose
     * bodies have not exited when the budget elapses are reported as unfinished rather than awaited
     * further.
     *
     * @return the frozen result
     */
    TaskGroupResult<R> finish() {
        return exit().finish(null);
    }

    /**
     * Returns the caller's exit protocol without waiting. After admission the caller must finish
     * or abort it to release the group and revoke its bindings, even if no result can be delivered.
     */
    ScopeExit<TaskGroupReport, TaskGroupResult<R>> exit() {
        return new ScopeExit<>(
                groupName,
                groupToken,
                closeGrace,
                executionExit,
                bindingLifetime,
                this::awaitConvergence,
                this::awaitObservations,
                report -> TaskGroupFreezer.freeze(report, memberStates, terminal, values, executionExit));
    }

    private TaskGroupReport awaitConvergence() {
        try {
            return com.google.common.base.Verify.verifyNotNull(Uninterruptibles.getUninterruptibly(completion));
        } catch (ExecutionException impossible) {
            throw new AssertionError("group completion cannot fail", impossible);
        }
    }

    /** An exceptional handoff has no caller left to finish or observe the group result. */
    void finishUndelivered(ParRuntime runtime) {
        exit().abort(runtime);
    }

    private boolean awaitObservations(long budget, long start) {
        return ScopeExit.awaitObservations(
                Iterables.transform(membersAndTerminal, member -> member.view),
                budget,
                start,
                "member observation signal");
    }

    public Optional<TaskFuture<?>> findMember(String memberName) {
        return Optional.ofNullable(memberIndex.views.get(memberName));
    }

    /**
     * Every plain member's future, keyed by name in declaration order. The terminal combine is not
     * part of this map; see {@link #terminalFuture()}.
     */
    public ImmutableMap<String, TaskFuture<?>> members() {
        return memberIndex.views;
    }

    /**
     * The future of the plain member at a zero-based declaration position.
     *
     * <p>The position is the order the {@code par} calls were written, not the order tasks
     * completed in: completion order never changes an index. The terminal combine does not occupy a
     * position.
     *
     * @throws IndexOutOfBoundsException if {@code index} is negative or not less than the member
     *     count; the message carries both
     */
    public TaskFuture<?> futureAt(int index) {
        return memberIndex.at(index).view;
    }

    /**
     * The future of the named plain member.
     *
     * @throws NullPointerException if {@code name} is null
     * @throws IllegalArgumentException if no member was declared with that name; the message carries
     *     the name
     */
    public TaskFuture<?> futureOf(String name) {
        return memberIndex.named(name);
    }

    <T> TaskFuture<T> futureOf(TaskKey<T> key) {
        return memberIndex.keyed(key);
    }

    /**
     * The terminal combine's future, or empty when the group declares no combine.
     *
     * <p>Emptiness reports the declaration, not the result type: a combine declared with a {@code
     * Void} result still yields a present future that succeeds with null.
     */
    public Optional<TaskFuture<R>> terminalFuture() {
        MemberState combine = terminal;
        return combine == null ? Optional.empty() : Optional.of(castView(combine));
    }

    /**
     * Cancels every unfinished member without waiting for user code to stop.
     *
     * <p>This is the cancel-only entry: it issues the cancellation request and returns. Use {@link
     * #close()} when the calling thread should also wait, within the group's close grace, for task
     * executions to exit, and {@link #awaitExecutionExit(Duration)} to wait with an independently
     * chosen budget.
     */
    public void cancel() {
        groupToken.cancelFromCaller();
    }

    /**
     * Cancels every unfinished member, then waits for task executions to exit within the close grace,
     * and returns.
     *
     * <p>The close grace is a cleanup budget set through {@link GroupStart#closeGrace(Duration)}.
     * When never configured, the wait budget is derived from the group's remaining execution
     * deadline at close time: a close triggered by an expired deadline returns right after
     * cancelling, and an execution that ignores interruption can hold this method at most until the
     * deadline. An explicit grace overrides the derivation; {@link Duration#ZERO} makes this method
     * cancel-only, equivalent to {@link #cancel()}.
     *
     * <p>Cancellation is idempotent; every call may wait for executions that have not exited yet, but
     * the grace never extends the group's execution deadline and does not revive cancelled tasks.
     * The group's executors are never shut down, and user code that ignores interruption may keep
     * running after this method returns.
     *
     * <p>If the calling thread is interrupted on entry, the cancellation still runs and the wait is
     * skipped with the interrupt flag preserved; an interruption during the wait likewise restores
     * the flag and returns. This method adds no checked exception.
     *
     * <p>A normal return does not by itself make resources used by task executions safe to release;
     * confirm execution exit with {@link #awaitExecutionExit(Duration)} first.
     *
     * @throws IllegalStateException if called from within a task execution of this group, including a
     *     nested inline call on the same thread
     */
    @Override
    public void close() {
        ExecutionExitTracker.cancelAndAwaitExecutionExit(
                () -> {
                    if (!completion.isDone()) {
                        cancel();
                    }
                },
                executionExit,
                ExecutionExitTracker.closeGraceBudgetNanos(closeGrace, groupToken));
        bindingLifetime.close();
    }

    /**
     * Waits until every task execution of this group — all members and the terminal combine — has
     * exited, or the budget elapses.
     *
     * <p>Execution exit means the user {@code Callable} returned or threw and its {@code finally}
     * completed. A {@code true} result also covers tasks that will never be entered (cancelled,
     * rejected, or never submitted) and establishes a happens-before edge from every task execution's
     * writes to this thread; once {@code true}, the result cannot be invalidated by a task starting
     * late. A {@code true} result also guarantees that every member's {@link
     * TaskFuture#completionFuture()} holds its final snapshot. A {@code false} result means the
     * budget elapsed while an execution or the publication of its snapshot was still pending.
     * Pending executions include tasks that have not started yet.
     *
     * <p>This method never cancels tasks and does not require a prior {@link #close()}; the budget
     * is an independent cleanup wait that neither extends the group's execution deadline nor
     * revives cancelled tasks. A zero timeout performs a single check.
     *
     * @param timeout the cleanup wait budget
     * @return {@code true} if all task executions exited within the budget
     * @throws NullPointerException if {@code timeout} is null
     * @throws IllegalArgumentException if {@code timeout} is negative
     * @throws IllegalStateException if called from within a task execution of this group, including a
     *     nested inline call on the same thread
     * @throws InterruptedException if the calling thread is interrupted before or during the wait
     */
    public boolean awaitExecutionExit(Duration timeout) throws InterruptedException {
        long startNanos = System.nanoTime();
        if (!executionExit.awaitExecutionExit(timeout)) {
            return false;
        }
        long budgetNanos = Deadlines.saturatedNanos(timeout);
        for (MemberState member : membersAndTerminal) {
            if (!ExecutionExitTracker.awaitSettled(
                    member.view.completionFuture(), budgetNanos, startNanos, "member observation signal")) {
                return false;
            }
        }
        return true;
    }

    /**
     * Package-private probe for reference-release tests: whether the engine future of the plain
     * member at a declaration position has released its callable holder.
     *
     * @throws IndexOutOfBoundsException if {@code index} is out of range
     */
    @VisibleForTesting
    boolean callableReleasedAt(int index) {
        return memberIndex.at(index).callableReleased();
    }

    /**
     * Package-private probe for reference-release tests: whether the engine future of the named
     * member — or of the terminal combine — has released its callable holder.
     *
     * @throws NullPointerException if {@code name} is null
     * @throws IllegalArgumentException if no member or combine was declared with that name
     */
    @VisibleForTesting
    boolean callableReleased(String name) {
        checkNotNull(name, "name cannot be null");
        for (MemberState member : membersAndTerminal) {
            if (member.name.equals(name)) {
                return member.callableReleased();
            }
        }
        throw new IllegalArgumentException("no member named '" + name + "'");
    }

    @SuppressWarnings("unchecked")
    private static <T> TaskFuture<T> castView(MemberState member) {
        return (TaskFuture<T>) member.view;
    }

    void start(ParRuntime global, TaskGroupDefinition definition) {
        start(global, definition, new ParRuntime.Admission());
    }

    void start(ParRuntime global, TaskGroupDefinition definition, ParRuntime.Admission admission) {
        if (memberStates.isEmpty() && terminal == null) {
            completeEmpty();
            return;
        }
        registerCompletionObservers();
        bindTokens(global, definition, admission);
    }

    /** Registers completion observers before any bind can cancel a member. */
    private void registerCompletionObservers() {
        for (MemberState member : memberStates) {
            member.future.addListener(() -> memberCompleted(member), directExecutor());
        }
        if (terminal != null) {
            terminal.future.addListener(() -> memberCompleted(terminal), directExecutor());
        }
    }

    /** Admits cancellation and binds the group and every tighter member deadline before submission. */
    @SuppressWarnings("FutureReturnValueIgnored")
    private void bindTokens(ParRuntime global, TaskGroupDefinition definition, ParRuntime.Admission admission) {
        CancellationToken.RequestCancellationLink cancellation = null;
        try {
            cancellation = definition.admitCancellation(groupToken);
            ScopeJoin.bind(groupToken, observedFutures(), NO_SUBMISSION, global.timeoutScheduler(), joinPolicy);
            for (MemberState member : membersAndTerminal) {
                bindMemberDeadline(member, global);
            }
        } catch (Throwable failure) {
            if (cancellation != null) {
                cancellation.sever();
            }
            abandonStartup(failure, admission);
            bindingLifetime.close();
            throw failure;
        }
    }

    /** Registers timeout escalation before binding only a deadline tighter than the group's. */
    @SuppressWarnings("FutureReturnValueIgnored")
    private void bindMemberDeadline(MemberState member, ParRuntime global) {
        CancellationToken memberToken = member.context.multiTaskContext().cancellationToken();
        memberToken.addStateListener(state -> {
            if (state == CancellationToken.State.TIMEOUT) {
                groupToken.timeoutCancel();
            }
        });
        if (memberToken.deadlineNanos() >= groupToken.deadlineNanos()) {
            return;
        }
        ScopeJoin.bind(memberToken, Collections.singletonList(member.future), NO_SUBMISSION, global.timeoutScheduler());
    }

    /** Retire every prepared member, including any suffix that was never submitted. */
    private void abandonStartup(Throwable failure, ParRuntime.Admission admission) {
        if (admission.attempt != null) {
            // Retiring the group token can cancel any member inline.
            for (MemberState member : membersAndTerminal) {
                member.context.multiTaskContext().cancellationToken().beginRecovery();
                member.future.beginRecovery();
            }
        }
        admission.retireStartup(groupToken, failure);
        for (MemberState member : membersAndTerminal) {
            // One broken cancellation listener can interrupt the parent cascade. Signal the
            // task's abort hooks independently before falling back to future cancellation.
            CancellationToken token = member.context.multiTaskContext().cancellationToken();
            admission.recover(failure, token::commitAncestorCancellation);
            admission.recover(failure, token::releaseDeadline);
            admission.recordCancellationFailure(token);
            admission.cancelPrepared(member.future, failure);
            AdoptedSource source = member.adopted;
            if (source != null) {
                // An unconnected mirror cannot release its exit slot by cancellation alone.
                admission.recover(failure, () -> source.abandon(failure, admission));
            }
        }
    }

    private List<ListenableFuture<Object>> observedFutures() {
        List<ListenableFuture<Object>> futures = new ArrayList<>(membersAndTerminal.size());
        for (MemberState member : membersAndTerminal) {
            futures.add(member.future);
        }
        return futures;
    }

    void submitPrepared(ParRuntime runtime, ParRuntime.Admission admission) {
        try {
            for (MemberState member : memberStates) {
                member.submit();
            }
            if (terminal != null && memberStates.isEmpty()) {
                submitTerminalOnce();
            }
        } catch (Throwable failure) {
            abandonStartup(failure, admission);
            admission.afterFailure(() -> exit().abort(runtime, admission));
            throw failure;
        }
    }

    /**
     * Submits the prepared combine to its own executor exactly once, with no group state lock held.
     * The submission runs on the convergence callback thread (or the submit thread for an empty
     * group); the executor decides where the execution runs, including inline execution for a direct
     * executor. A recognized thread pool's inline rejection fallback is refused. A combine that
     * lost to cancellation is never submitted, and a cancellation racing the submission still
     * cannot enter user code because the future's phase claim guards the call.
     */
    private void submitTerminalOnce() {
        MemberState combine = terminal;
        if (combine == null) {
            return;
        }
        if (!terminalSubmitted.compareAndSet(false, true)) {
            return;
        }
        combine.submit();
    }

    private void memberCompleted(MemberState member) {
        if (!member.counted.compareAndSet(false, true)) {
            return;
        }
        try {
            member.termination = classifyMemberTermination(member);
            TaskTermination<Object> observedTermination = member.termination;

            if (member != terminal && observedTermination.kind() == TaskTermination.Kind.SUCCESS) {
                memberSuccesses.incrementAndGet();
            }
            if (terminal != null && memberSuccesses.get() == memberStates.size()) {
                submitTerminalOnce();
            }

            if (joinPolicy == JoinPolicy.FAIL_FAST && cancelledDirectly(observedTermination)) {
                cancelGroupAndUnfinishedMembers();
            }
            if (member != terminal) {
                skipCombineAfterAllMembersSettled();
            }
        } finally {
            if (completedTasks.incrementAndGet() == totalTasks) {
                converge();
            }
        }
    }

    /**
     * Under {@link JoinPolicy#AWAIT_ALL}, cancels a declared combine once every member has settled
     * and at least one did not succeed: nothing else would ever settle it, and the convergence
     * barrier counts it. Fail-fast commits on the group token before the cascade, so the combine
     * reads {@code ABORTED_BY_FAIL_FAST}. Call once per settled member, after its own success has
     * been counted.
     */
    private void skipCombineAfterAllMembersSettled() {
        if (joinPolicy != JoinPolicy.AWAIT_ALL || terminal == null) {
            return;
        }
        /* Each member's completion counts its success before this increment, so the RMW chain on
         * settledMembers publishes every success count to the thread that settles the last member.
         * The cascade completes the combine, whose own completion runs nested on this thread before
         * the calling member is counted by the convergence barrier, so convergence never waits for
         * a combine nothing else would settle. */
        if (settledMembers.incrementAndGet() == memberStates.size() && memberSuccesses.get() < memberStates.size()) {
            groupToken.failFastCancel();
        }
    }

    /**
     * Cancels the group token and the token of every member that has not finished, after a member
     * was cancelled directly. The group token commits first so the cascade reads one committed
     * group state; finished members keep their recorded termination.
     */
    private void cancelGroupAndUnfinishedMembers() {
        groupToken.cancel();
        for (MemberState other : membersAndTerminal) {
            if (!other.future.isDone()) {
                other.context.multiTaskContext().cancellationToken().cancel();
            }
        }
    }

    /**
     * Returns whether the termination is a cancellation with the supplied reason kind, reading the
     * reason only for cancellation terminations.
     */
    private static boolean hasCancellationReason(TaskTermination<?> termination, CancellationReason.Kind kind) {
        return termination.kind() == TaskTermination.Kind.CANCELLED
                && com.google.common.base.Verify.verifyNotNull(termination.cancellationReason())
                                .kind()
                        == kind;
    }

    /**
     * Returns whether the termination records a direct member cancellation: no framework
     * cancellation path committed on the member or group token, so the member future was cancelled
     * directly — by the caller or by an adopted source cancelled from outside.
     */
    private static boolean cancelledDirectly(TaskTermination<?> termination) {
        return hasCancellationReason(termination, CancellationReason.Kind.CANCELLED_BY_CALLER);
    }

    /**
     * Attributes a settled member's termination: submission rejection first, then cancellation from
     * the member and group tokens' committed states, then success or failure from the future
     * itself. The member's future must be done. As a side effect, a future that completed
     * exceptionally records its cause into {@code member.failure}, which the member snapshot retains.
     */
    private TaskTermination<Object> classifyMemberTermination(MemberState member) {
        if (member.future.isCancelled()) {
            return TaskTermination.cancelled(com.google.common.base.Verify.verifyNotNull(
                    memberCancellation(member, CancellationReason.cancelledByCaller(member.name))));
        }
        ImmediateResult<Object> outcome = FailurePreservingFuture.settledResult(member.future);
        member.failure = outcome.throwable();
        if (TokenOutcomes.mayReflectCancellation(outcome, member.future)) {
            CancellationReason reason = memberCancellation(member, null);
            if (reason != null) {
                return TaskTermination.cancelled(reason);
            }
        }
        return outcome.termination();
    }

    /**
     * Returns the cancellation reason of a settled member from its member and group deadlines and
     * the group's cancellation state, or {@code whenUncommitted} when no framework cancellation
     * path committed.
     */
    private @Nullable CancellationReason memberCancellation(
            MemberState member, @Nullable CancellationReason whenUncommitted) {
        if (member.context.multiTaskContext().cancellationToken().state() == CancellationToken.State.TIMEOUT) {
            return CancellationReason.deadlineExceeded(member.name);
        }
        return TokenOutcomes.cancellationReason(groupToken, member.name, whenUncommitted);
    }

    /**
     * Publishes the final group decision after every task's termination is available. The values
     * future is terminal before the convergence future is published.
     */
    private void converge() {
        MemberState failed = failedTask();
        ScopeTermination decided = deriveScopeTermination(failed);
        TaskGroupReport result = snapshot(decided);
        try {
            publishValues(decided);
        } catch (Throwable failure) {
            if (!values.isDone()) {
                try {
                    values.cancel(false);
                } catch (Throwable listenerFailure) {
                    ParRuntime.suppressCleanupFailure(failure, listenerFailure);
                }
            }
            logValuesFailure(failure);
        }
        completion.set(result);
    }

    /**
     * Reports a values publication failure without ever letting the report itself become a failure:
     * the logging backend is caller-supplied configuration, and a backend that throws would otherwise
     * escape this recovery path and skip the completion publication it exists to protect.
     */
    private void logValuesFailure(Throwable failure) {
        try {
            LOGGER.error("TaskGroup '{}' could not publish its values", groupName, failure);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Settles {@link #values} from the termination the group converged on. The three branches are
     * the documented completion contract: a value, the recorded failure, or a cancellation. It is
     * never left pending, so waiting on it cannot outlive the group.
     */
    private void publishValues(ScopeTermination decided) {
        if (decided.successful()) {
            values.set(memberIndex.successfulValues());
            return;
        }
        Throwable failure = decided.failure();
        if (failure != null) {
            values.setException(failure);
        } else {
            values.cancel(false);
        }
    }

    /**
     * Derives the group scope termination from the frozen member and combine terminations and the
     * group token, in this order: the first task recorded {@code FAILED} ({@code failed}); success
     * when every member and the combine succeeded; the first member cancelled directly, as {@code
     * CANCELLED_BY_MEMBER}; the caller's own cancellation of the group; and the group token's
     * committed state, defaulting to the caller when no path committed. The result depends only
     * on frozen data, never on the order in which members settled.
     */
    private ScopeTermination deriveScopeTermination(@Nullable MemberState failed) {
        if (failed != null) {
            return ScopeTermination.failed(
                    com.google.common.base.Verify.verifyNotNull(
                            com.google.common.base.Verify.verifyNotNull(failed.termination)
                                    .failureCause(),
                            "a recorded failed task carries no failure cause"),
                    failed.name);
        }
        boolean allSuccess = memberSuccesses.get() == memberStates.size()
                && (terminal == null
                        || com.google.common.base.Verify.verifyNotNull(terminal.termination)
                                        .kind()
                                == TaskTermination.Kind.SUCCESS);
        if (allSuccess) {
            return ScopeTermination.succeeded();
        }
        for (MemberState member : membersAndTerminal) {
            if (cancelledDirectly(com.google.common.base.Verify.verifyNotNull(member.termination))) {
                return ScopeTermination.cancelled(CancellationReason.cancelledByMember(member.name));
            }
        }
        if (groupToken.cancelledByCaller()) {
            return ScopeTermination.cancelled(CancellationReason.cancelledByCaller(groupName));
        }
        /* A committed fail-fast with no recorded failure and no direct member cancellation is only
         * reachable through the package-private token handle, so it honestly reads
         * ABORTED_BY_FAIL_FAST. */
        return ScopeTermination.cancelled(com.google.common.base.Verify.verifyNotNull(TokenOutcomes.cancellationReason(
                groupToken, groupName, CancellationReason.cancelledByCaller(groupName))));
    }

    /**
     * Returns the first task whose termination is {@code FAILED}: members in declaration order,
     * then the terminal combine, or {@code null} when none failed. Read at convergence only, when
     * every termination is recorded.
     */
    private @Nullable MemberState failedTask() {
        for (MemberState member : membersAndTerminal) {
            TaskTermination<Object> termination = com.google.common.base.Verify.verifyNotNull(
                    member.termination, "member termination is recorded before convergence");
            if (termination.kind() == TaskTermination.Kind.FAILED) {
                return member;
            }
        }
        return null;
    }

    private void completeEmpty() {
        values.set(memberIndex.successfulValues());
        completion.set(snapshot(ScopeTermination.succeeded()));
    }

    /** The observation reads the report signal without retaining the running group. */
    private static TaskFuture<TaskGroupReport> reportView(
            String name, CancellationToken token, SettableFuture<TaskGroupReport> report) {
        return Task.of(name, token, report, TaskObservation.of(() -> groupSummary(report), report));
    }

    /**
     * The group-level observation summary of the settled convergence future. The convergence future
     * is only ever set with a result — convergence never fails or cancels it — so a failure here is
     * an implementation defect.
     */
    private static TaskExitObservation<TaskGroupReport> groupSummary(SettableFuture<TaskGroupReport> completion) {
        try {
            return TaskExitObservation.groupSummary(com.google.common.base.Verify.verifyNotNull(
                    Futures.getDone(completion), "group result is committed before observation"));
        } catch (ExecutionException impossible) {
            throw new AssertionError("group convergence future cannot fail", impossible);
        }
    }

    private TaskGroupReport snapshot(ScopeTermination decided) {
        ImmutableMap.Builder<String, TaskExitObservation<?>> snapshots =
                ImmutableMap.builderWithExpectedSize(memberStates.size());
        for (MemberState member : memberStates) {
            snapshots.put(member.name, memberSnapshot(member));
        }
        return new TaskGroupReport(
                groupId,
                groupName,
                startTimeNanos,
                System.nanoTime(),
                deadlineNanos,
                snapshots.build(),
                terminal == null ? null : memberSnapshot(terminal),
                decided);
    }

    private static TaskExitObservation<?> memberSnapshot(MemberState member) {
        return TaskExitObservation.memberSnapshot(
                member.name,
                member.context.multiTaskContext().unitId(),
                com.google.common.base.Verify.verifyNotNull(
                        member.termination, "member termination is recorded before convergence"),
                member.failure,
                member.context.submitTimeNanos(),
                member.context.startTimeNanos(),
                member.context.endTimeNanos());
    }

    /** Returns a member or terminal awaited by the caller; member-to-combine data flow adds no edge. */
    private @Nullable ExecutorIdentity targetAt(int index) {
        return membersAndTerminal.get(index).context.multiTaskContext().executor();
    }

    /** Declaration-ordered lookups for plain members. The terminal combine has its own view. */
    static final class MemberIndex {
        private final ImmutableList<MemberState> ordered;
        private final ImmutableList<String> names;
        private final ImmutableList<TaskKey<?>> keys;
        private final ImmutableMap<String, TaskFuture<?>> views;

        MemberIndex(ImmutableList<MemberState> ordered) {
            this.ordered = ordered;
            // Results retain names and keys. A key-set view of the map could retain all live futures.
            ImmutableList.Builder<String> names = ImmutableList.builderWithExpectedSize(ordered.size());
            ImmutableList.Builder<TaskKey<?>> keys = ImmutableList.builderWithExpectedSize(ordered.size());
            ImmutableMap.Builder<String, TaskFuture<?>> views = ImmutableMap.builderWithExpectedSize(ordered.size());
            for (MemberState member : ordered) {
                names.add(member.name);
                keys.add(member.key);
                views.put(member.name, member.view);
            }
            this.names = names.build();
            this.keys = keys.build();
            this.views = views.build();
        }

        /** Builds a detached value view after every plain member has been classified as successful. */
        GroupValues successfulValues() {
            List<@Nullable Object> collected = new ArrayList<>(ordered.size());
            for (MemberState member : ordered) {
                TaskTermination<Object> termination = com.google.common.base.Verify.verifyNotNull(
                        member.termination, "member '%s' has no recorded termination", member.name);
                com.google.common.base.Verify.verify(
                        termination.successful(), "member '%s' has not completed successfully", member.name);
                collected.add(termination.value());
            }
            return GroupValues.of(names, keys, collected);
        }

        private MemberState at(int index) {
            if (index < 0 || index >= ordered.size()) {
                throw new IndexOutOfBoundsException(
                        "index " + index + " is out of bounds for a group with " + ordered.size() + " members");
            }
            return ordered.get(index);
        }

        private TaskFuture<?> named(String name) {
            checkNotNull(name, "name cannot be null");
            TaskFuture<?> view = views.get(name);
            if (view == null) {
                throw new IllegalArgumentException("no member named '" + name + "'");
            }
            return view;
        }

        @SuppressWarnings("ReferenceEquality")
        private <T> TaskFuture<T> keyed(TaskKey<T> key) {
            checkNotNull(key, "key cannot be null");
            for (MemberState member : ordered) {
                if (member.key == key) {
                    return castView(member);
                }
            }
            throw new IllegalArgumentException("no member declared with task key '" + key + "'");
        }
    }

    /** Internal per-run state of one frozen member or of the terminal combine. */
    static final class MemberState {
        final TaskKey<?> key;
        final String name;

        /**
         * The engine object, never handed to the caller: the prepared task future submitted to the
         * executor, or an adopted member's mirror of its source.
         */
        final FailurePreservingFuture<Object> future;

        /** The caller-facing view of {@link #future}; carries the member name and the member token. */
        final Task<Object> view;

        private final TaskExecutionContext context;
        private final @Nullable ExecutionPhaseHintFuture<Object> prepared;
        private final @Nullable Executor executor;
        private final @Nullable AdoptedSource adopted;

        // A member records its outcome before incrementing memberSuccesses. The callback
        // observing all successes submits the combine, publishing those writes to its executor.
        // Independently, completedTasks publishes every outcome to the convergence callback
        // and completion hands that state to the freezing caller.
        private @Nullable TaskTermination<Object> termination;
        private @Nullable Throwable failure;

        /**
         * Read the settled result after convergence. Each listener records termination before
         * incrementing the barrier, and the last listener publishes the group report.
         */
        ImmediateResult<Object> freezeResult() {
            return ImmediateResult.fromTask(
                    view,
                    com.google.common.base.Verify.verifyNotNull(
                            termination, "member termination is recorded before freezing"));
        }

        /** Only an attached external source can keep executing after preparation fails. */
        @Nullable
        ListenableFuture<?> adoptedExecutionExit() {
            return adopted == null
                    ? null
                    : com.google.common.base.Verify.verifyNotNull(context.executionRecord())
                            .terminal();
        }

        /** One-shot guard that keeps this member from being counted twice by the barrier. */
        private final AtomicBoolean counted = new AtomicBoolean();

        private MemberState(
                TaskKey<?> key,
                TaskExecutionContext context,
                FailurePreservingFuture<Object> future,
                Task<Object> view,
                @Nullable ExecutionPhaseHintFuture<Object> prepared,
                @Nullable Executor executor,
                @Nullable AdoptedSource adopted) {
            this.key = key;
            this.name = key.name();
            this.context = context;
            this.future = future;
            this.view = view;
            this.prepared = prepared;
            this.executor = executor;
            this.adopted = adopted;
        }

        /** A member or combine whose prepared execution the library submits to {@code executor}. */
        static MemberState prepared(
                TaskKey<?> key,
                TaskExecutionContext context,
                ExecutionPhaseHintFuture<Object> future,
                Executor executor) {
            Task<Object> view = Task.of(key.name(), context.multiTaskContext().cancellationToken(), future);
            return new MemberState(key, context, future, view, future, executor, null);
        }

        /** A member whose result is an adopted source, mirrored into the future the group binds. */
        static MemberState adopted(TaskKey<?> key, TaskExecutionContext context, AdoptedSource adopted) {
            FailurePreservingFuture<Object> mirror = adopted.mirror();
            Task<Object> view = Task.of(
                    key.name(),
                    context.multiTaskContext().cancellationToken(),
                    mirror,
                    TaskObservation.forTask(context, mirror));
            return new MemberState(key, context, mirror, view, null, null, adopted);
        }

        /**
         * Starts this member after the binds: submits a prepared execution once
         * unless it already settled, or connects an adopted source — always, so a
         * mirror cancelled before this point still cancels its source.
         */
        private void submit() {
            AdoptedSource source = adopted;
            if (source != null) {
                source.connect();
                return;
            }
            ExecutionPhaseHintFuture<Object> task = com.google.common.base.Verify.verifyNotNull(prepared);
            if (!task.isDone()) {
                task.submitPrepared(com.google.common.base.Verify.verifyNotNull(executor));
            }
        }

        /** Whether the prepared execution reference is released; an adopted member never held one. */
        private boolean callableReleased() {
            ExecutionPhaseHintFuture<Object> task = prepared;
            return task == null || task.callableReleased();
        }
    }
}
