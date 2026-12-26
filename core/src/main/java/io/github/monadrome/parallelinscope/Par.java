package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.collect.ImmutableList.toImmutableList;

import com.google.common.base.Verify;
import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.errorprone.annotations.CheckReturnValue;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.IntStream;
import org.jspecify.annotations.Nullable;

/**
 * An execution entry bound to one executor in a {@link ParRuntime}.
 *
 * <p>Provides synchronous batch execution with bounded parallelism, deadlines, a per-batch {@link
 * JoinPolicy} (fail-fast by default), and frozen results. Nested executions inherit cancellation and cannot extend an
 * enclosing deadline. New executions are rejected once the owning runtime begins shutdown.
 */
public final class Par {

    /** Null-object submission canceller: a single task carries no submission pipeline to stop. */
    private static final ListenableFuture<@Nullable Void> NO_SUBMISSION = Futures.immediateVoidFuture();

    private final ParRuntime runtime;
    private final ExecutorRuntime executorRuntime;
    private final ParId id;

    private Par(ParRuntime runtime, ParId id, ExecutorRuntime executorRuntime) {
        this.runtime = Objects.requireNonNull(runtime, "runtime cannot be null");
        this.executorRuntime = Objects.requireNonNull(executorRuntime, "executorRuntime cannot be null");
        this.id = Objects.requireNonNull(id, "id cannot be null");
    }

    static Par forRuntime(ParRuntime runtime, ParId id, ExecutorRuntime executorRuntime) {
        return new Par(runtime, id, executorRuntime);
    }

    /** Returns the owning immutable ParRuntime. */
    public ParRuntime runtime() {
        return runtime;
    }

    /** Returns the logical id this entry is registered under. */
    public ParId id() {
        return id;
    }

    /**
     * The executor this entry is bound to, as the kernel sees it: identity, submission executor,
     * and queue facts. Callers read those through it; this class keeps no forwarders for them.
     */
    ExecutorRuntime executorRuntime() {
        return executorRuntime;
    }

    /**
     * Starts a single-use batch declaration. Its timeout starts at the terminal operation.
     *
     * @throws NullPointerException if name or timeout is null
     * @throws IllegalArgumentException if name is blank or timeout is not positive
     */
    @CheckReturnValue
    public BatchStart batch(String name, Duration timeout) {
        return batch(BatchOptions.timeout(name, timeout));
    }

    /**
     * Starts a single-use batch that inherits the deadline of the task enclosing execution.
     * The draft itself can be created outside that task on the same thread.
     *
     * @throws NullPointerException if name is null
     * @throws IllegalArgumentException if name is blank
     */
    @CheckReturnValue
    public BatchStart batchInheriting(String name) {
        return batch(BatchOptions.inheritTimeout(name));
    }

    /**
     * Starts a fresh, thread-confined declaration from reusable immutable options.
     * No work is admitted until the terminal operation.
     *
     * @throws NullPointerException if options is null
     */
    @CheckReturnValue
    public BatchStart batch(BatchOptions options) {
        return new BatchDraft.Start(this, checkNotNull(options, "options cannot be null"));
    }

    /**
     * Executes a batch using the executor bound when the owning {@link ParRuntime} was built.
     *
     * <p>The supplied elements are shallow-copied into an input-ordered snapshot before execution;
     * elements must be non-null. Callers must not mutate a non-concurrent collection while it is
     * being copied. The snapshot size limits parallelism. Null input, an empty collection or an
     * empty snapshot returns an empty result without submitting work. When invoked within another
     * scoped task, the child batch inherits cancellation and cannot outlive its parent's deadline.
     * The selected executor never changes per call and is not owned by this {@code Par}. Once the
     * owning {@link ParRuntime} is closed, this method throws {@link IllegalStateException} before
     * submitting any task.
     *
     * <p>This call waits for all results, ignoring interruptions while waiting and restoring the
     * interrupt flag afterward. Interruption of this caller does not cancel the batch. Deadline,
     * fail-fast, and ancestor cancellation still interrupt task runners. A source declared through
     * {@link BatchOptions#cancelOn(ListenableFuture)} cancels on any completion and interrupts
     * running executions the same way. Cleanup waits within {@link BatchOptions#closeGrace(Duration)} (or
     * the remaining deadline when unset); inspect {@link TaskBatchResult#executionExitConfirmed()}
     * before releasing resources shared by direct executions; nested calls must confirm their own exit
     * separately. Direct executors and CallerRunsPolicy may execute executions on this caller; their
     * existing interrupt isolation applies during that execution, separately from the uninterruptible
     * waiting policy.
     *
     * @param elements input elements, or {@code null} for an empty batch
     * @param function synchronous mapping function, run at most once for each submitted element; it
     *     may return {@code null}, which completes the element as {@code SUCCESS} with a null value
     * @param options immutable per-batch request; it cannot select an executor
     * @throws NullPointerException if {@code options} or {@code function} is null (checked before
     *     the empty-batch shortcut), or the input contains a null element
     * @throws IllegalArgumentException if the options declare an inherited timeout and no scoped
     *     task encloses this call
     * @throws IllegalStateException if the owning ParRuntime has begun shutdown
     */
    public <T, R> TaskBatchResult<R> map(
            @Nullable Collection<T> elements,
            Function<? super T, ? extends @Nullable R> function,
            BatchOptions options) {
        ScopeTiming timing = runtime.startTiming();
        TaskBatchResult<R> result =
                this.<T, R>submitBatch(elements, function, options).finishWithTiming(timing);
        if (runtime.statistics != null) {
            runtime.statistics.scope(options.name(), ParRuntimeStats.Kind.BATCH).record(result, timing);
        }
        return result;
    }

    /**
     * Executes a batch and then, only when every element succeeded, one terminal combine over the
     * element values.
     *
     * <p>The combine is a scoped task whose TTL context is captured on the calling thread. It
     * shares the batch's deadline and cancellation lifecycle and is submitted to {@code combinePar}
     * exactly once, only after every element succeeded. When any element fails, is cancelled, or
     * the deadline expires first, the combine never runs and its result is terminal: cancelled with
     * the batch's attribution, or failed with {@code SUBMISSION_REJECTED} when its own executor
     * rejected it. Under {@link JoinPolicy#AWAIT_ALL} the combine is cancelled, with {@code
     * ABORTED_BY_FAIL_FAST}, only once every element has settled. The
     * combiner receives the element values in input order; successful null elements appear as
     * null entries. One execution budget covers both the elements and the combine, and the call
     * returns only after their results settle and bounded cleanup has been attempted.
     *
     * <p>Everything {@link #map} documents about synchronous waiting, interruption, close grace,
     * and borrowed executors applies to this method as well. The converging thread submits the
     * combine. For a recognized pool, a saturated {@code CallerRunsPolicy} cannot run the combine
     * body on that thread during handoff. The guard reports {@code SUBMISSION_REJECTED} if it
     * settles the future first. An earlier cancellation keeps its reason. Direct executors can
     * run the combine inline. See {@link Combiner}.
     *
     * @param elements input elements; must contain at least one element — a combine over an empty
     *     batch has no fan-out to summarize, mirroring the group's rejection of an
     *     empty-with-combine declaration
     * @param function synchronous mapping function, as in {@link #map}
     * @param options immutable per-batch request; it cannot select an executor
     * @param combinePar the entry whose executor runs the terminal combine; must belong to the same
     *     {@link ParRuntime}
     * @param combiner the terminal combiner; it may throw any checked exception, recorded as
     *     {@code USER_CODE_FAILURE} with the original cause
     * @return the frozen element results plus the terminal combine's result and observation
     * @throws NullPointerException if {@code options}, {@code function}, {@code combinePar}, or
     *     {@code combiner} is null, or the input contains a null element
     * @throws IllegalArgumentException if {@code elements} is null or empty, if the options declare
     *     an inherited timeout and no scoped task encloses this call, or if {@code combinePar}
     *     belongs to a different {@link ParRuntime}
     * @throws IllegalStateException if the owning ParRuntime has begun shutdown
     */
    public <T, R, C> BatchCombinedResult<R, C> mapAndCombine(
            @Nullable Collection<T> elements,
            Function<? super T, ? extends @Nullable R> function,
            BatchOptions options,
            Par combinePar,
            Combiner<List<@Nullable R>, C> combiner) {
        ScopeTiming timing = runtime.startTiming();
        Objects.requireNonNull(options, "options cannot be null");
        Objects.requireNonNull(function, "function cannot be null");
        Objects.requireNonNull(combinePar, "combinePar cannot be null");
        checkNotNull(combiner, "combiner cannot be null");
        BatchCombinedResult<R, C> result = runtime.whileOpen(
                () -> mapAndCombineWhileOpen(elements, function, options, combinePar, combiner, timing));
        if (runtime.statistics != null) {
            runtime.statistics
                    .scope(options.name(), ParRuntimeStats.Kind.COMBINED_BATCH)
                    .record(result, timing);
        }
        return result;
    }

    void checkCombinePar(Par combinePar) {
        if (combinePar.runtime() != runtime) {
            throw new IllegalArgumentException(
                    "combinePar '" + combinePar.id() + "' belongs to a different ParRuntime");
        }
    }

    private <T, R, C> BatchCombinedResult<R, C> mapAndCombineWhileOpen(
            @Nullable Collection<T> elements,
            Function<? super T, ? extends @Nullable R> function,
            BatchOptions options,
            Par combinePar,
            Combiner<List<@Nullable R>, C> combiner,
            @Nullable ScopeTiming timing) {
        checkCombinePar(combinePar);
        MultiTaskContext parent =
                MultiTaskContext.requireDeadlineSource(options.timeout().orElse(null), "call timeout(Duration)");
        if (elements == null || elements.isEmpty()) {
            throw emptyCombineInput();
        }
        MultiTaskContext unit = admitUnit(options.spec(), elements.size(), parent);
        PreparedBatch<R> batch = prepareBatch(elements, function, unit, options, true);
        if (batch == null) {
            throw emptyCombineInput();
        }
        PreparedCombine<R, C> terminal = batch.prepareCombine(combinePar, combiner);
        return batch.start(terminal).finishCombined(terminal.view, timing);
    }

    private static IllegalArgumentException emptyCombineInput() {
        return new IllegalArgumentException(
                "mapAndCombine requires at least one element; use Par.map for an empty batch");
    }

    /**
     * Runs every element as a candidate and returns as soon as {@code k} of them have succeeded,
     * cancelling the rest.
     *
     * <p>{@code k} counts successful input positions: equal values, repeated inputs, and
     * successful nulls count independently. "First" is the order in which the race accepts each
     * candidate's settled outcome, not input order. A failed, rejected, or cancelled candidate is
     * a miss; the race continues while {@code k} successes remain reachable, and the miss that
     * makes them unreachable ends it as {@code FAILED} or {@code CANCELLED} with that miss's own
     * cause or reason. The deadline, a {@link BatchOptions#cancelOn(ListenableFuture)} source, or an
     * enclosing scope that stops the race first ends it as {@code CANCELLED} with the usual
     * attribution. One decision is frozen; no later event changes it.
     *
     * <p>When the race is decided, no further element is handed to the executor and every
     * unfinished candidate is cancelled with interruption, including nested scopes running inside
     * it. After a win those candidates read {@link CancellationReason.Kind#QUORUM_REACHED}, and the
     * race's termination stays {@code SUCCESS}; a nested scope sees cancellation by its parent
     * scope. A candidate cancelled before it starts never enters {@code function}. Cancellation
     * does not kill threads, purge foreign queues, or roll back external side effects.
     *
     * <p>{@link BatchOptions#parallelism(int)} limits concurrent candidates, not winners, so a
     * parallelism below {@code k} is valid. The race decides when the batch ends, so {@link
     * JoinPolicy#AWAIT_ALL} is rejected. Synchronous waiting, interruption of this caller, close
     * grace, and borrowed executors behave as in {@link #map}: every result is terminal on return,
     * and {@link BatchRaceResult#executionExitConfirmed()} reports whether interrupted candidates
     * have also exited.
     *
     * @param k the number of successes that win, {@code 1 <= k <= elements.size()}
     * @param elements the candidates' inputs; must contain at least one element, none null
     * @param function synchronous mapping function, run at most once for each submitted element; it
     *     may return {@code null}, which counts as a success
     * @param options immutable per-batch request; it cannot select an executor
     * @return the frozen candidate results, the race termination, and the winner positions
     * @throws NullPointerException if {@code options} or {@code function} is null, or the input
     *     contains a null element
     * @throws IllegalArgumentException if {@code elements} is null or empty, {@code k} is outside
     *     {@code [1, elements.size()]}, the options request {@link JoinPolicy#AWAIT_ALL}, or the
     *     options declare an inherited timeout and no scoped task encloses this call
     * @throws IllegalStateException if the owning ParRuntime has begun shutdown
     */
    public <T, R> BatchRaceResult<R> raceK(
            int k,
            @Nullable Collection<T> elements,
            Function<? super T, ? extends @Nullable R> function,
            BatchOptions options) {
        ScopeTiming timing = runtime.startTiming();
        checkNotNull(options, "options cannot be null");
        checkNotNull(function, "function cannot be null");
        if (elements == null || elements.isEmpty()) {
            throw new IllegalArgumentException("raceK requires at least one element");
        }
        int size = elements.size();
        if (k < 1 || k > size) {
            throw new IllegalArgumentException("k must be between 1 and " + size + " for " + size + " elements: " + k);
        }
        if (options.joinPolicy() == JoinPolicy.AWAIT_ALL) {
            throw new IllegalArgumentException("raceK decides on its own rule; remove joinPolicy(AWAIT_ALL)");
        }
        BatchRaceResult<R> result = runtime.whileOpen(() -> raceWhileOpen(k, elements, function, options, timing));
        if (runtime.statistics != null) {
            runtime.statistics.scope(options.name(), ParRuntimeStats.Kind.RACE).record(result, timing);
        }
        return result;
    }

    private <T, R> BatchRaceResult<R> raceWhileOpen(
            int k,
            Collection<T> elements,
            Function<? super T, ? extends @Nullable R> function,
            BatchOptions options,
            @Nullable ScopeTiming timing) {
        MultiTaskContext parent =
                MultiTaskContext.requireDeadlineSource(options.timeout().orElse(null), "call timeout(Duration)");
        MultiTaskContext admission = admitUnit(options.spec(), elements.size(), parent);
        ImmutableList<T> list = snapshotInputs(elements, admission);
        if (k > list.size()) {
            admission.cancellationToken().cancel();
            throw new IllegalArgumentException(
                    "k must be between 1 and " + list.size() + " for " + list.size() + " elements: " + k);
        }
        MultiTaskContext unit = admission.forSnapshot(list.size());
        ScopeContext inputs = options.resolveContext(ScopeContext.current());
        runtime.executorDependencies().record(unit.parentExecutor(), unit.executor());
        ExecutionExitTracker executionExit = ExecutionExitTracker.create(list.size());
        List<ExecutionPhaseHintFuture<R>> tasks = IntStream.range(0, list.size())
                .mapToObj(index -> TaskSubmissions.<R>prepare(
                        new TaskExecutionContext(unit, index, System.nanoTime(), executionExit.register(unit)),
                        inputs,
                        () -> function.apply(list.get(index))))
                .collect(toImmutableList());
        SlidingWindowSubmitter<R> submitter = new SlidingWindowSubmitter<>(
                executorRuntime.submissionExecutor(),
                unit,
                executionExit,
                options.closeGrace().orElse(null));
        ImmutableList<Task<R>> views = submitter.viewsFor(tasks);
        QuorumRace race = new QuorumRace(k, views);
        SettableFuture<Object> submitCanceller = SettableFuture.create();
        CancellationToken token = unit.cancellationToken();
        CancellationToken.RequestCancellationLink cancellation = options.admitCancellation(token);
        ListenableFuture<?> completion;
        try {
            completion = token.bindRace(views, submitCanceller, runtime.timeoutScheduler(), race);
        } catch (RuntimeException | Error failure) {
            if (cancellation != null) {
                cancellation.sever();
            }
            throw failure;
        }
        runtime.trackAdmission(completion, executionExit);
        TaskBatch<R> batch = submitter.submitAll(tasks, views);
        submitCanceller.setFuture(batch.submitCanceller());
        return batch.finishRace(race, timing);
    }

    /** Copies input references while releasing the admitted token if snapshot validation fails. */
    private static <T> ImmutableList<T> snapshotInputs(Collection<T> elements, MultiTaskContext unit) {
        try {
            return ImmutableList.copyOf(elements);
        } catch (RuntimeException | Error failure) {
            unit.cancellationToken().cancel();
            throw failure;
        }
    }

    private MultiTaskContext admitUnit(UnitSpec spec, int taskCount, @Nullable MultiTaskContext parent) {
        return MultiTaskContext.resolve(MultiTaskContext.resolution(spec, taskCount)
                .structuralParent(parent)
                .ticker(runtime.ticker())
                .timeoutScheduler(runtime.timeoutScheduler())
                .executor(this));
    }

    /**
     * Takes the snapshot inside admission, before installing request cancellation.
     * An empty snapshot cancels the admitted token and returns {@code null}.
     * Otherwise the prepared mapper window is ready to bind.
     */
    private <T, R> @Nullable PreparedBatch<R> prepareBatch(
            Collection<T> elements,
            Function<? super T, ? extends @Nullable R> function,
            MultiTaskContext admission,
            BatchOptions options,
            boolean withCombine) {
        ImmutableList<T> list = snapshotInputs(elements, admission);
        if (list.isEmpty()) {
            admission.cancellationToken().cancel();
            return null;
        }
        MultiTaskContext unit = admission.forSnapshot(list.size());
        ScopeContext inputs = options.resolveContext(ScopeContext.current());
        if (!withCombine) {
            runtime.executorDependencies().record(unit.parentExecutor(), unit.executor());
        }
        ExecutionExitTracker executionExit = ExecutionExitTracker.create(list.size() + (withCombine ? 1 : 0));
        ImmutableList<ExecutionPhaseHintFuture<R>> tasks = IntStream.range(0, list.size())
                .mapToObj(index -> {
                    // A mapper can outlive cleanup. Keep only its own input in the callable.
                    T item = list.get(index);
                    return TaskSubmissions.<R>prepare(
                            new TaskExecutionContext(unit, index, System.nanoTime(), executionExit.register(unit)),
                            inputs,
                            () -> function.apply(item));
                })
                .collect(toImmutableList());
        return new PreparedBatch<>(unit, options, inputs, executionExit, tasks);
    }

    /** A nonempty mapper window. Every view is ready for binding before any handoff. */
    private final class PreparedBatch<R> {
        private final MultiTaskContext unit;
        private final BatchOptions options;
        private final ScopeContext inputs;
        private final ExecutionExitTracker executionExit;
        private final ImmutableList<ExecutionPhaseHintFuture<R>> tasks;
        private final SlidingWindowSubmitter<R> submitter;
        private final ImmutableList<Task<R>> views;

        PreparedBatch(
                MultiTaskContext unit,
                BatchOptions options,
                ScopeContext inputs,
                ExecutionExitTracker executionExit,
                ImmutableList<ExecutionPhaseHintFuture<R>> tasks) {
            this.unit = unit;
            this.options = options;
            this.inputs = inputs;
            this.executionExit = executionExit;
            this.tasks = tasks;
            submitter = new SlidingWindowSubmitter<>(
                    executorRuntime.submissionExecutor(),
                    unit,
                    executionExit,
                    options.closeGrace().orElse(null));
            views = submitter.viewsFor(tasks);
        }

        /** Captures the terminal context on the caller while the batch admission is still open. */
        <C> PreparedCombine<R, C> prepareCombine(Par combinePar, Combiner<List<@Nullable R>, C> combiner) {
            CancellationToken batchToken = unit.cancellationToken();
            MultiTaskContext terminalUnit =
                    MultiTaskContext.resolve(MultiTaskContext.resolution(new UnitSpec(unit.name(), 1, null), 1)
                            .structuralParent(unit)
                            .cancellationParent(unit.cancellationToken())
                            .deadlineCeilingNanos(unit.deadlineNanos())
                            .executor(combinePar));
            /* The combine's token has no bind of its own, so a TIMEOUT it commits itself (a checkpoint
             * reaching the shared deadline before the batch timer) must reach the batch token, which is
             * the one that cancels the combine and attributes it; a group member escalates the same way. */
            terminalUnit.cancellationToken().addStateListener(state -> {
                if (state == CancellationToken.State.TIMEOUT) {
                    batchToken.timeoutCancel();
                }
            });
            runtime.executorDependencies().record(unit.parentExecutor(), unit.executor(), terminalUnit.executor());
            TaskExecutionContext context =
                    new TaskExecutionContext(terminalUnit, 0, System.nanoTime(), executionExit.register(terminalUnit));
            return new PreparedCombine<>(views, context, inputs, batchToken, combinePar.executorRuntime(), combiner);
        }

        /** Binds the full scope once, then hands only the mapper tasks to the window. */
        TaskBatch<R> start(@Nullable PreparedCombine<R, ?> terminal) {
            List<? extends ListenableFuture<?>> bound = terminal == null
                    ? views
                    : ImmutableList.<ListenableFuture<?>>builderWithExpectedSize(views.size() + 1)
                            .addAll(views)
                            .add(terminal.view)
                            .build();
            SettableFuture<Object> submitCanceller = SettableFuture.create();
            ListenableFuture<?> completion = bindAll(unit.cancellationToken(), options, bound, submitCanceller);
            if (terminal != null) {
                terminal.listen(views);
            }
            runtime.trackAdmission(completion, executionExit);
            TaskBatch<R> batch = submitter.submitAll(tasks, views);
            submitCanceller.setFuture(batch.submitCanceller());
            return batch;
        }
    }

    /** One deferred execution. Its input contains only the pinned logical outcomes of the mappers. */
    private static final class PreparedCombine<R, C> {
        private final CancellationToken batchToken;
        private final Executor executor;
        private final ImmutableList<ListenableFuture<TaskTermination<R>>> outcomes;
        private final ExecutionPhaseHintFuture<C> future;
        private final Task<C> view;
        private final AtomicBoolean submitted = new AtomicBoolean();

        PreparedCombine(
                ImmutableList<Task<R>> views,
                TaskExecutionContext context,
                ScopeContext inputs,
                CancellationToken batchToken,
                ExecutorRuntime target,
                Combiner<List<@Nullable R>, C> combiner) {
            this.batchToken = batchToken;
            executor = target.submissionExecutor();
            outcomes = views.stream().map(Task::terminationFuture).collect(toImmutableList());
            future = TaskSubmissions.prepare(context, inputs, () -> combiner.apply(settledValues()));
            if (target.threadPoolBacked()) {
                future.forbidInlineExecution();
            }
            view = Task.of(context.multiTaskContext().name(), batchToken, future);
        }

        /**
         * Register on the prepared views after bind. An inline combine inside pin publication
         * would delay the last mapper's bind listener, letting a late cancellation undo success.
         */
        void listen(ImmutableList<Task<R>> views) {
            CancellationToken.allSettled(views).addListener(this::elementsSettled, MoreExecutors.directExecutor());
        }

        private void elementsSettled() {
            // Cancellation commits before it cancels the bound future. During that gap even
            // a successful last mapper must skip handoff. A later cancellation still reaches
            // the already bound future and competes with its execution claim.
            if (!allSucceeded()) {
                // Bind can stop a fail-fast batch earlier. Under await-all this is the only
                // path that cancels the skipped combine after an element failure.
                batchToken.failFastCancel();
            } else if (submitted.compareAndSet(false, true)
                    && !future.isDone()
                    && batchToken.state() == CancellationToken.State.RUNNING) {
                future.submitPrepared(executor);
            }
        }

        /** An abort can turn a normally returned value into a logical cancellation. */
        private boolean allSucceeded() {
            for (ListenableFuture<TaskTermination<R>> outcome : outcomes) {
                try {
                    // Cancellation during bind can settle a view before its pin listener returns.
                    if (!outcome.isDone()
                            || !Verify.verifyNotNull(Futures.getDone(outcome)).successful()) {
                        return false;
                    }
                } catch (ExecutionException brokenPin) {
                    // Skip the terminal so that freezing can surface the broken attribution.
                    return false;
                }
            }
            return true;
        }

        /** Collects the values on the combine executor from the same successful outcomes. */
        private List<@Nullable R> settledValues() {
            List<@Nullable R> values = new ArrayList<>(outcomes.size());
            for (ListenableFuture<TaskTermination<R>> outcome : outcomes) {
                try {
                    values.add(Verify.verifyNotNull(Futures.getDone(outcome)).value());
                } catch (ExecutionException impossible) {
                    throw new AssertionError("successful element attribution cannot fail", impossible);
                }
            }
            return values;
        }
    }

    /**
     * Admits the declared cancellation source and binds every prepared view in one call. The bind's
     * element type is an inference artifact — every entry is a {@code ListenableFuture<?>} — so the
     * raw cast is confined here.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private ListenableFuture<?> bindAll(
            CancellationToken token,
            BatchOptions options,
            List<? extends ListenableFuture<?>> futures,
            ListenableFuture<?> submitCanceller) {
        CancellationToken.RequestCancellationLink cancellation = options.admitCancellation(token);
        try {
            return token.bind((List) futures, submitCanceller, runtime.timeoutScheduler(), options.joinPolicy());
        } catch (RuntimeException | Error failure) {
            if (cancellation != null) {
                cancellation.sever();
            }
            throw failure;
        }
    }

    <T, R> TaskBatch<R> submitBatch(
            @Nullable Collection<T> elements,
            Function<? super T, ? extends @Nullable R> function,
            BatchOptions options) {
        com.google.common.base.Preconditions.checkNotNull(options, "options cannot be null");
        com.google.common.base.Preconditions.checkNotNull(function, "function cannot be null");
        return runtime.whileOpen(() -> mapWhileOpen(elements, function, options));
    }

    /**
     * Submits one scoped task to the executor bound when the owning {@link ParRuntime} was built.
     *
     * <p>This is the unary entry point of the same pipeline {@link #map} uses: the task gets its
     * own child {@link CancellationToken} with the resolved deadline, a TTL snapshot taken on this
     * thread, an observation future published on completion, and structured cancellation from any
     * enclosing scope. A deadline that expires before the task starts never enters user code.
     *
     * @param taskName the task name reported on the returned future
     * @param task the task execution
     * @param options immutable per-task request; it cannot select an executor
     * @return the task's future view, carrying its name and cancellation attribution
     * @throws IllegalArgumentException if the options declare an inherited timeout and no scoped
     *     task encloses this call
     * @throws IllegalStateException if the owning ParRuntime has begun shutdown
     */
    <T> TaskFuture<T> submit(String taskName, Callable<T> task, TaskOptions options) {
        Objects.requireNonNull(task, "task cannot be null");
        Objects.requireNonNull(options, "options cannot be null");
        return runtime.whileOpen(() -> submitWhileOpen(taskName, task, options));
    }

    private <T> TaskFuture<T> submitWhileOpen(String taskName, Callable<T> task, TaskOptions options) {
        MultiTaskContext parent =
                MultiTaskContext.requireDeadlineSource(options.timeout().orElse(null), "call timeout(Duration)");
        MultiTaskContext unit = admitUnit(options.spec(taskName), 1, parent);
        ExecutionExitTracker executionExit = ExecutionExitTracker.create(1);
        runtime.executorDependencies().record(unit.parentExecutor(), unit.executor());
        TaskExecutionContext taskContext =
                new TaskExecutionContext(unit, 0, System.nanoTime(), executionExit.register(unit));
        ExecutionPhaseHintFuture<T> future =
                TaskSubmissions.prepare(taskContext, options.resolveContext(ScopeContext.current()), task);
        Task<T> view = Task.of(unit.name(), unit.cancellationToken(), future);
        ListenableFuture<?> completion = unit.cancellationToken()
                .bind(Collections.singletonList(future), NO_SUBMISSION, runtime.timeoutScheduler());
        runtime.trackAdmission(completion, executionExit);
        future.submitPrepared(executorRuntime.submissionExecutor());
        return view;
    }

    private <T, R> TaskBatch<R> mapWhileOpen(
            @Nullable Collection<T> elements,
            Function<? super T, ? extends @Nullable R> function,
            BatchOptions options) {
        int taskCount = elements == null ? 0 : elements.size();
        MultiTaskContext parent =
                MultiTaskContext.requireDeadlineSource(options.timeout().orElse(null), "call timeout(Duration)");
        if (elements == null || elements.isEmpty()) return emptyBatchResult();
        MultiTaskContext unit = admitUnit(options.spec(), taskCount, parent);
        PreparedBatch<R> batch = prepareBatch(elements, function, unit, options, false);
        return batch == null ? emptyBatchResult() : batch.start(null);
    }

    private static <T> TaskBatch<T> emptyBatchResult() {
        return TaskBatch.of(ImmutableList.of());
    }
}
