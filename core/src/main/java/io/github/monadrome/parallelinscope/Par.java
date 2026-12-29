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

    /**
     * Returns the owning immutable ParRuntime.
     *
     * @return the runtime that owns this registration
     */
    public ParRuntime runtime() {
        return runtime;
    }

    /**
     * Returns the logical id this entry is registered under.
     *
     * @return the logical registration key for this entry
     */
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
     * Starts a single-use batch declaration. The terminal operation starts the batch timeout
     * after the initial size check and before copying the elements.
     *
     * @param name the nonblank batch name
     * @param timeout the positive budget shared by the batch elements
     * @return a fresh declaration bound to this entry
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
     * @param name the nonblank batch name
     * @return a fresh declaration that resolves the enclosing deadline at execution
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
     * @param options the name, timeout and settings for this batch
     * @return a new declaration independent of other uses of these options
     * @throws NullPointerException if options is null
     */
    @CheckReturnValue
    public BatchStart batch(BatchOptions options) {
        return new BatchDraft.Start(this, checkNotNull(options, "options cannot be null"));
    }

    private static @Nullable MultiTaskContext batchParent(BatchOptions options) {
        return MultiTaskContext.requireDeadlineSource(options.timeout().orElse(null), "use par.batch(name, timeout)");
    }

    /** Admits and finishes a consumed {@link MappedBatch} synchronously. */
    <T, R> TaskBatchResult<R> runBatch(BatchDraft.Mapping<T, R> mapping) {
        return new AbstractScope<TaskBatch<R>, TaskBatchResult<R>>(
                runtime, mapping.options.name(), ParRuntimeStats.Kind.BATCH) {
            @Override
            ScopeExit<TaskBatch<R>, TaskBatchResult<R>> start(ParRuntime.Admission admission) {
                return Par.this
                        .<T, R>mapWhileOpen(mapping.elements, mapping.function, mapping.options, admission)
                        .exit();
            }
        }.run(ParRuntimeStats.Counts::record);
    }

    /** Prepares the mappers and terminal together under a single budget. */
    <T, R, C> BatchCombinedResult<R, C> runCombinedBatch(
            BatchDraft.Mapping<T, R> mapping, Par combinePar, Combiner<List<@Nullable R>, C> combiner) {
        return new AbstractScope<Task<C>, BatchCombinedResult<R, C>>(
                runtime, mapping.options.name(), ParRuntimeStats.Kind.COMBINED_BATCH) {
            @Override
            ScopeExit<Task<C>, BatchCombinedResult<R, C>> start(ParRuntime.Admission admission) {
                return combineWhileOpen(mapping, combinePar, combiner, admission);
            }
        }.run(ParRuntimeStats.Counts::record);
    }

    private <T, R, C> ScopeExit<Task<C>, BatchCombinedResult<R, C>> combineWhileOpen(
            BatchDraft.Mapping<T, R> mapping,
            Par combinePar,
            Combiner<List<@Nullable R>, C> combiner,
            ParRuntime.Admission admission) {
        BatchOptions options = mapping.options;
        Collection<T> elements = mapping.elements;
        MultiTaskContext parent = batchParent(options);
        if (elements == null || elements.isEmpty()) {
            throw emptyCombineInput();
        }
        MultiTaskContext initialContext = admitUnit(options.spec(), elements.size(), parent);
        ImmutableList<T> list = snapshotInputs(elements, initialContext, admission);
        if (list.isEmpty()) {
            throw emptyCombineInput();
        }
        PreparedBatch<R> batch = prepareBatch(list, mapping.function, initialContext, options, true, admission);
        PreparedCombine<R, C> terminal;
        try {
            terminal = batch.prepareCombine(combinePar, combiner);
        } catch (Throwable failure) {
            discardPrepared(initialContext, batch.bindingLifetime, batch.tasks, failure, admission);
            throw failure;
        }
        return batch.start(terminal, admission).combinedExit(terminal.view);
    }

    private static IllegalArgumentException emptyCombineInput() {
        return new IllegalArgumentException(
                "a combined batch requires at least one element; use runAll without combine for an empty batch");
    }

    /** The mapped stage checked the policy and positive quorum without reading the collection. */
    <T, R> BatchRaceResult<R> runRace(int k, BatchDraft.Mapping<T, R> mapping) {
        return new AbstractScope<QuorumRace, BatchRaceResult<R>>(
                runtime, mapping.options.name(), ParRuntimeStats.Kind.RACE) {
            @Override
            ScopeExit<QuorumRace, BatchRaceResult<R>> start(ParRuntime.Admission admission) {
                return raceWhileOpen(k, mapping, admission);
            }
        }.run(ParRuntimeStats.Counts::record);
    }

    private <T, R> ScopeExit<QuorumRace, BatchRaceResult<R>> raceWhileOpen(
            int k, BatchDraft.Mapping<T, R> mapping, ParRuntime.Admission admission) {
        BatchOptions options = mapping.options;
        Collection<T> elements = mapping.elements;
        MultiTaskContext parent = batchParent(options);
        final String emptyInput = "raceK requires at least one element";
        if (elements == null || elements.isEmpty()) {
            throw new IllegalArgumentException(emptyInput);
        }
        MultiTaskContext initialContext = admitUnit(options.spec(), elements.size(), parent);
        ImmutableList<T> list = snapshotInputs(elements, initialContext, admission);
        if (list.isEmpty()) {
            throw new IllegalArgumentException(emptyInput);
        }
        // The admission size is only an estimate. The copied positions decide whether k is possible.
        if (k > list.size()) {
            cancelUnusedInput(initialContext, admission);
            throw new IllegalArgumentException(
                    "k must be between 1 and " + list.size() + " for " + list.size() + " elements: " + k);
        }
        return this.<T, R>prepareBatch(list, mapping.function, initialContext, options, false, admission)
                .race(k, admission);
    }

    /** Releases the admitted token if copying fails or leaves no work to bind. */
    private static <T> ImmutableList<T> snapshotInputs(
            Collection<T> elements, MultiTaskContext unit, ParRuntime.Admission admission) {
        ImmutableList<T> list;
        try {
            list = ImmutableList.copyOf(elements);
        } catch (Throwable failure) {
            // A collection implemented in another JVM language can also throw a checked exception.
            cancelUnusedInput(unit, admission);
            throw failure;
        }
        if (list.isEmpty()) {
            cancelUnusedInput(unit, admission);
        }
        return list;
    }

    /** Cancellation itself can throw. Keep its original precedence over an input error. */
    private static void cancelUnusedInput(MultiTaskContext unit, ParRuntime.Admission admission) {
        if (admission.attempt != null) {
            admission.attempt.recovering = true;
        }
        try {
            unit.cancellationToken().cancel();
        } catch (Throwable failure) {
            if (admission.attempt != null) {
                admission.attempt.recoveryFailed = true;
            }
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

    /** Prepares every mapper and its view from the validated nonempty snapshot. */
    private <T, R> PreparedBatch<R> prepareBatch(
            ImmutableList<T> list,
            Function<? super T, ? extends @Nullable R> function,
            MultiTaskContext initialContext,
            BatchOptions options,
            boolean withCombine,
            ParRuntime.Admission admission) {
        MultiTaskContext unit = initialContext.forSnapshot(list.size());
        BindingLifetime bindingLifetime = options.openBindings();
        ImmutableList.Builder<ExecutionPhaseHintFuture<R>> tasks = ImmutableList.builderWithExpectedSize(list.size());
        try {
            ResolvedBindings inputs = options.resolveContext(ResolvedBindings.current(), bindingLifetime);
            if (!withCombine) {
                runtime.executorDependencies().record(unit.parentExecutor(), unit.executor());
            }
            ExecutionExitTracker executionExit = ExecutionExitTracker.create(list.size() + (withCombine ? 1 : 0));
            for (int index = 0; index < list.size(); index++) {
                // A mapper can outlive cleanup. Keep only its own input in the callable.
                T item = list.get(index);
                tasks.add(TaskSubmissions.prepare(
                        new TaskExecutionContext(unit, index, System.nanoTime(), executionExit.register(unit)),
                        inputs,
                        () -> function.apply(item)));
            }
            return new PreparedBatch<>(unit, options, inputs, bindingLifetime, executionExit, tasks.build());
        } catch (Throwable failure) {
            discardPrepared(unit, bindingLifetime, tasks.build(), failure, admission);
            throw failure;
        }
    }

    /** Preparation can stop before all slots exist. Release the prefix without awaiting missing slots. */
    private static void discardPrepared(
            MultiTaskContext unit,
            BindingLifetime bindings,
            Iterable<? extends FailurePreservingFuture<?>> prefix,
            Throwable failure,
            ParRuntime.Admission admission) {
        admission.retireStartup(unit.cancellationToken(), failure);
        admission.cancelPrepared(prefix, failure);
        bindings.close();
    }

    /** A nonempty mapper window. Every view is ready for binding before any handoff. */
    private final class PreparedBatch<R> {
        private final MultiTaskContext unit;
        private final BatchOptions options;
        private final ResolvedBindings inputs;
        private final BindingLifetime bindingLifetime;
        private final ExecutionExitTracker executionExit;
        private final ImmutableList<ExecutionPhaseHintFuture<R>> tasks;
        private final SlidingWindowSubmitter<R> submitter;
        private final ImmutableList<Task<R>> views;
        private final SettableFuture<Object> submitCanceller = SettableFuture.create();

        PreparedBatch(
                MultiTaskContext unit,
                BatchOptions options,
                ResolvedBindings inputs,
                BindingLifetime bindingLifetime,
                ExecutionExitTracker executionExit,
                ImmutableList<ExecutionPhaseHintFuture<R>> tasks) {
            this.unit = unit;
            this.options = options;
            this.inputs = inputs;
            this.bindingLifetime = bindingLifetime;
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
        TaskBatch<R> start(@Nullable PreparedCombine<R, ?> terminal, ParRuntime.Admission admission) {
            List<? extends Task<?>> bound = terminal == null
                    ? views
                    : ImmutableList.<Task<?>>builderWithExpectedSize(views.size() + 1)
                            .addAll(views)
                            .add(terminal.view)
                            .build();
            return submit(bound, terminal, null, admission);
        }

        /** Subscribe to every candidate's pinned outcome before admitting cancellation. */
        ScopeExit<QuorumRace, BatchRaceResult<R>> race(int k, ParRuntime.Admission admission) {
            QuorumRace race = new QuorumRace(k, views);
            return submit(views, null, race, admission).raceExit(race);
        }

        /**
         * Own the whole window from request registration until the caller receives the run.
         * A source can retain a listener and then throw, even before the first bind.
         */
        private TaskBatch<R> submit(
                List<? extends Task<?>> bound,
                @Nullable PreparedCombine<R, ?> terminal,
                @Nullable QuorumRace race,
                ParRuntime.Admission admission) {
            CancellationToken token = unit.cancellationToken();
            CancellationToken.RequestCancellationLink cancellation = null;
            try {
                cancellation = options.admitCancellation(token);
                ListenableFuture<?> completion = race == null
                        ? ScopeJoin.bind(
                                token, bound, submitCanceller, runtime.timeoutScheduler(), options.joinPolicy())
                        : race.bindRace(token, submitCanceller, runtime.timeoutScheduler());
                if (terminal != null) {
                    terminal.listen(views);
                }
                // An inline mapper can close the runtime during the first handoff.
                runtime.trackAdmission(completion, executionExit);
                TaskBatch<R> batch = submitter.submitAll(tasks, views, bindingLifetime);
                submitCanceller.setFuture(batch.submitCanceller());
                return batch;
            } catch (Throwable failure) {
                if (cancellation != null) {
                    cancellation.sever();
                }
                // Token termination severs the parent link. An escaping callback
                // may interrupt the cascade, leaving individual tasks or the submit signal pending.
                admission.retireStartup(token, failure);
                admission.cancelPrepared(tasks, failure);
                if (terminal != null) {
                    admission.cancelPrepared(terminal.future, failure);
                }
                admission.recover(failure, () -> submitCanceller.cancel(true));
                admission.afterFailure(() -> ScopeExit.abort(
                        runtime,
                        unit.name(),
                        executionExit,
                        token,
                        options.closeGrace().orElse(null),
                        bindingLifetime,
                        (budget, start) ->
                                ScopeExit.awaitObservations(bound, budget, start, "batch observation signal"),
                        admission));
                throw failure;
            }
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
                ResolvedBindings inputs,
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
            ScopeJoin.allSettled(views).addListener(this::elementsSettled, MoreExecutors.directExecutor());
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

    <T, R> TaskBatch<R> submitBatch(
            @Nullable Collection<T> elements,
            Function<? super T, ? extends @Nullable R> function,
            BatchOptions options) {
        com.google.common.base.Preconditions.checkNotNull(options, "options cannot be null");
        com.google.common.base.Preconditions.checkNotNull(function, "function cannot be null");
        return runtime.whileOpen(
                admission -> mapWhileOpen(elements, function, options, admission), TaskBatch::finishUndelivered);
    }

    /**
     * Submits one scoped task to the executor bound when the owning {@link ParRuntime} was built.
     *
     * <p>This is the unary entry point of the same pipeline {@link MappedBatch#runAll} uses: the task gets its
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
        ExecutionPhaseHintFuture<T> future = TaskSubmissions.prepare(
                taskContext, options.resolveContext(ResolvedBindings.current(), BindingLifetime.DEFAULT), task);
        Task<T> view = Task.of(unit.name(), unit.cancellationToken(), future);
        ListenableFuture<?> completion = ScopeJoin.bind(
                unit.cancellationToken(), Collections.singletonList(future), NO_SUBMISSION, runtime.timeoutScheduler());
        runtime.trackAdmission(completion, executionExit);
        future.submitPrepared(executorRuntime.submissionExecutor());
        return view;
    }

    private <T, R> TaskBatch<R> mapWhileOpen(
            @Nullable Collection<T> elements,
            Function<? super T, ? extends @Nullable R> function,
            BatchOptions options,
            ParRuntime.Admission admission) {
        int taskCount = elements == null ? 0 : elements.size();
        MultiTaskContext parent = batchParent(options);
        if (elements == null || elements.isEmpty()) return emptyBatchResult();
        MultiTaskContext initialContext = admitUnit(options.spec(), taskCount, parent);
        ImmutableList<T> list = snapshotInputs(elements, initialContext, admission);
        if (list.isEmpty()) return emptyBatchResult();
        return this.<T, R>prepareBatch(list, function, initialContext, options, false, admission)
                .start(null, admission);
    }

    private static <T> TaskBatch<T> emptyBatchResult() {
        return TaskBatch.of(ImmutableList.of());
    }
}
