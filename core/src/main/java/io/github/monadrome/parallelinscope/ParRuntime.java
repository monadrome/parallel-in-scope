package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Verify.verify;

import com.alibaba.ttl.TtlUnwrap;
import com.alibaba.ttl.threadpool.TtlExecutors;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Ticker;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSetMultimap;
import com.google.common.collect.Sets;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.Monitor;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.errorprone.annotations.CheckReturnValue;
import com.google.errorprone.annotations.MustBeClosed;
import io.github.monadrome.parallelinscope.CancellationTarget.Recovery;
import io.github.monadrome.parallelinscope.ScopeLifecycleMetrics.Attempt;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Immutable application execution topology containing logical {@link Par} entries.
 *
 * <p>Registration is a composition-root operation: after {@link Builder#build()}, the names,
 * policies, and executor bindings cannot change. This is an application-scoped resource, normally
 * created at the composition root and closed during application or container shutdown. It owns its
 * deadline timer and the threads that run timeout actions. Best-effort diagnostics use
 * a dedicated daemon when construction permits it.
 * While one handler is busy this runtime drops further announcements. Registered executors
 * are borrowed and are never shut down by this object.
 *
 * <p>{@link #close()} immediately rejects new batch and group executions.
 * Runs admitted before closing retain their submission, timeout, and cancellation processing while
 * the framework-owned services drain; {@code close()} itself does not wait for those runs to
 * finish.
 */
public final class ParRuntime implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(ParRuntime.class);
    private final ImmutableMap<ParId, Par> pars;
    private final @Nullable ParId defaultId;
    private final ExecutorDependencyGraph executorDependencies;
    final @Nullable ParRuntimeStats statistics;
    final @Nullable ScopeLifecycleMetrics lifecycle;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicInteger activeAdmissions = new AtomicInteger();
    private final AtomicInteger activeBatches = new AtomicInteger();
    private final AtomicBoolean shutdownClaimed = new AtomicBoolean();
    /** Guarded by the quiescence monitor. Only successful service shutdown publishes this. */
    private boolean servicesShutdown;

    private final Monitor quiescenceMonitor = new Monitor();
    private final Set<ListenableFuture<@Nullable Void>> liveExecutionSignals = Sets.newConcurrentHashSet();

    private final Monitor.Guard quiescent = new Monitor.Guard(quiescenceMonitor) {
        @Override
        public boolean isSatisfied() {
            return servicesShutdown && liveExecutionSignals.isEmpty();
        }
    };

    private final Ticker ticker;

    private final Announcements announcements;
    private final ScheduledExecutorService timerService;
    private final ExecutorService timeoutActionPool;

    private final ScheduledExecutorService timeoutScheduler;

    private ParRuntime(Builder builder) {
        boolean timed = builder.timings || builder.lifecycle;
        statistics = builder.operations == null && !timed
                ? null
                : new ParRuntimeStats(
                        builder.operations == null ? ImmutableSet.of(ParRuntimeStats.OTHER) : builder.operations,
                        timed);
        lifecycle = builder.lifecycle ? new ScopeLifecycleMetrics(stats()) : null;
        this.ticker = builder.ticker == null ? Ticker.systemTicker() : builder.ticker;
        ThreadFactory factory = new ThreadFactoryBuilder()
                .setNameFormat("ParRuntime-services-%d")
                .setUncaughtExceptionHandler((worker, failure) ->
                        CancellationTarget.warnFailure(LOGGER, "Runtime service worker failed with", failure))
                .setDaemon(true)
                .build();
        ScheduledThreadPoolExecutor timer =
                new ScheduledThreadPoolExecutor(1, TtlExecutors.getDisableInheritableThreadFactory(factory));
        timer.setRemoveOnCancelPolicy(true);
        // An accepted alarm can still need a worker after the clock owner shuts down.
        timer.setContinueExistingPeriodicTasksAfterShutdownPolicy(true);
        this.timerService = timer;
        this.timeoutActionPool = Executors.newCachedThreadPool(factory);
        this.defaultId = builder.defaultId;
        this.announcements =
                builder.announcements != null ? new Announcements(builder.announcements) : Announcements.isolated();
        this.timeoutScheduler = builder.timeoutScheduler != null
                ? builder.timeoutScheduler
                : new DispatchingScheduledExecutorService(timerService, timeoutActionPool, factory, announcements);
        try {
            ImmutableMap.Builder<ParId, Par> builtPars = ImmutableMap.builderWithExpectedSize(builder.executors.size());
            Map<ExecutorIdentity, ExecutorRuntime> identityRuntimes = new LinkedHashMap<>();
            ImmutableSetMultimap.Builder<ExecutorIdentity, ParId> aliases = ImmutableSetMultimap.builder();
            for (Map.Entry<ParId, ExecutorService> entry : builder.executors.entrySet()) {
                ExecutorIdentity identity = new ExecutorIdentity(entry.getValue());
                ExecutorRuntime runtime = identityRuntimes.computeIfAbsent(
                        identity, ignored -> runtimeFor(entry.getKey(), entry.getValue(), announcements));
                aliases.put(identity, entry.getKey());
                builtPars.put(entry.getKey(), Par.forRuntime(this, entry.getKey(), runtime));
            }
            this.pars = builtPars.build();
            this.executorDependencies = new ExecutorDependencyGraph(aliases.build(), announcements);
            if (builder.timeoutScheduler == null) {
                // A lazy first start can copy the first request or fail after enqueue, before
                // schedule returns the handle required to remove the periodic retry.
                Announcements.preservingInterrupt(
                        () -> verify(timer.prestartCoreThread(), "deadline timer did not start"));
            }
        } catch (Throwable failure) {
            cleanupAfterFailure(timerService::shutdown);
            cleanupAfterFailure(timeoutActionPool::shutdown);
            cleanupAfterFailure(announcements::close);
            throw failure;
        }
    }

    /**
     * Inspects {@code executor} and creates its runtime. The caller's identity registry invokes this
     * factory only for the first alias, so its warnings and rejection checks run once per identity.
     * Warnings go through the guarded delivery in {@link Announcements}, like every other log
     * station: a logging handler that throws must not alter what {@code build()} observes.
     *
     * @throws IllegalArgumentException if the physical executor silently discards rejected tasks
     */
    private static ExecutorRuntime runtimeFor(ParId id, ExecutorService executor, Announcements announcements) {
        ExecutorService introspectable = TtlUnwrap.unwrap(executor);
        if (introspectable instanceof ThreadPoolExecutor) {
            RejectedExecutionHandler policy = ((ThreadPoolExecutor) introspectable).getRejectedExecutionHandler();
            if (policy instanceof ThreadPoolExecutor.DiscardPolicy
                    || policy instanceof ThreadPoolExecutor.DiscardOldestPolicy) {
                throw new IllegalArgumentException("Par '" + id + "' is registered with "
                        + introspectable.getClass().getName() + " using "
                        + policy.getClass().getName()
                        + ", which discards rejected tasks silently: submission of an"
                        + " overflowing task would never complete and the batch would hang. Register a"
                        + " pool with AbortPolicy instead, which fails such a submission as"
                        + " SUBMISSION_REJECTED.");
            }
        }
        if (TtlUnwrap.isWrapper(executor)) {
            announcements.deliver(() -> LOGGER.warn("Par '" + id + "' is registered with the TTL wrapper "
                    + executor.getClass().getName()
                    + "; register the physical pool instead. TTL capture then happens twice"
                    + " for every task: once at the executor boundary and once at prepare."));
        }
        return new ExecutorRuntime(executor);
    }

    /**
     * Starts a runtime topology. Register application-owned executors before {@link Builder#build()}.
     *
     * @return a new builder with no registered executors
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Returns the configured default {@link Par}.
     *
     * @return the entry selected by {@link Builder#defaultPar(ParId)}
     * @throws IllegalStateException if this runtime has no default entry
     */
    public Par defaultPar() {
        if (defaultId == null) throw new IllegalStateException("ParRuntime has no default Par");
        return par(defaultId);
    }

    /**
     * Returns the {@link Par} registered under the given id.
     *
     * @param id the registration key to resolve
     * @return the registered entry owned by this runtime
     * @throws NullPointerException if {@code id} is null
     * @throws IllegalArgumentException if no entry is registered under {@code id}
     */
    public Par par(ParId id) {
        Par value = pars.get(Objects.requireNonNull(id, "id cannot be null"));
        if (value == null) throw new IllegalArgumentException("no Par registered with id '" + id + "'");
        return value;
    }

    /**
     * Returns the {@link Par} registered under the given id, or empty when none is.
     *
     * @param id the registration key to look up
     * @return the entry if registered, otherwise an empty optional
     * @throws NullPointerException if {@code id} is null
     */
    public Optional<Par> find(ParId id) {
        return Optional.ofNullable(pars.get(Objects.requireNonNull(id, "id cannot be null")));
    }

    /**
     * Returns the dependencies recorded at nested admission by this runtime, including after
     * close. A nested batch, race or group adds dependencies from its caller's registered
     * executor to each selected executor, including combines and declared adopted producers.
     *
     * <p>Read {@link ExecutorDependencyReport#dependencies()} for all pairs or {@link
     * ExecutorDependencyReport#cyclicComponents()} for cycles. The runtime makes no starvation
     * prediction and emits no cycle warning. The first read after a change analyzes the graph.
     *
     * @return the current immutable snapshot
     */
    public ExecutorDependencyReport executorDependencyReport() {
        return executorDependencies.report();
    }

    /** The runtime's executor dependency graph, recorded at every nested admission. */
    ExecutorDependencyGraph executorDependencies() {
        return executorDependencies;
    }

    /**
     * Returns the immutable id-to-entry topology; ids are the registration keys.
     *
     * @return an immutable map of all registrations, including any default entry
     */
    public ImmutableMap<ParId, Par> pars() {
        return pars;
    }

    /**
     * Opens a one-shot task-group declaration with an explicit group timeout.
     *
     * <p>The chain accepts only {@link Par}s belonging to this {@code ParRuntime}, and building it
     * neither executes work nor captures the execution context. Execution budgets and TTL context
     * are resolved only at {@link GroupStep#runAll()} or {@link GroupStart#runAll()}. The group
     * timeout is a forced explicit choice: use this entry for an explicit budget, or {@link
     * #groupInheriting(String)} for a nested group that inherits an enclosing scoped task's
     * deadline.
     *
     * <p>The returned stage is single-use and single-threaded; see {@link GroupStart}.
     *
     * @param groupName the group name; diagnostics and result identity
     * @param timeout the group's explicit execution budget, positive; a duration whose deadline
     *     does not fit the clock range resolves to the latest representable deadline, never to "no
     *     deadline"
     * @return the stage for configuring group settings before the first member
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if the name is blank or the timeout is not positive
     */
    @CheckReturnValue
    public GroupStart group(String groupName, Duration timeout) {
        return groupDraft(groupName, timeout);
    }

    GroupDraft.Start groupDraft(String groupName, Duration timeout) {
        return new GroupDraft.Start(new GroupDraft(
                this, Validation.requireName(groupName, "group name"), Validation.requirePositive(timeout, "timeout")));
    }

    /**
     * Opens a one-shot task-group declaration that inherits its deadline from an enclosing scoped
     * task at submission time.
     *
     * <p>Submitting the chain from a thread with no enclosing scoped task fails at run preparation
     * with {@link IllegalArgumentException} before creating a group or future. See {@link
     * #group(String, Duration)} for the general contract.
     *
     * @param groupName the group name; diagnostics and result identity
     * @return a fresh group declaration that resolves its deadline at submission
     * @throws NullPointerException if {@code groupName} is null
     * @throws IllegalArgumentException if the name is blank
     */
    @CheckReturnValue
    public GroupStart groupInheriting(String groupName) {
        return groupDraftInheriting(groupName);
    }

    GroupDraft.Start groupDraftInheriting(String groupName) {
        return new GroupDraft.Start(new GroupDraft(this, Validation.requireName(groupName, "group name"), null));
    }

    /**
     * Starts the complete frozen group under the caller's admission. The reservation keeps
     * the scheduler available through the last tighter deadline bind and the initial submissions.
     */
    TaskGroup<?> submitPreparedGroup(
            TaskGroupDefinition definition, TaskGroupPreparation.RunBindings payloads, Admission admission) {
        TaskGroup<?> group = TaskGroupPreparation.prepare(this, definition, payloads, admission);
        group.start(this, definition, admission);
        group.submitPrepared(this, admission);
        return group;
    }

    /**
     * Returns whether shutdown has begun.
     *
     * <p>A {@code true} result means new executions are rejected.
     *
     * @return {@code true} once shutdown has begun, even if executions are still draining
     */
    public boolean closed() {
        return closed.get();
    }

    /**
     * Rejects new work and begins releasing framework-owned resources.
     *
     * <p>This method is idempotent and never shuts down a registered executor. It coordinates with
     * executions already being set up, so each either completes setup and returns its result or is
     * rejected before any task is submitted. Services drain runs admitted before shutdown. This
     * method does not wait for task executions to finish.
     *
     * <p>The thread releasing the last admission or retained result can initiate shutdown.
     * If a service refuses shutdown during this call, the exception reaches this caller.
     * A failure in a later completion callback leaves quiescence unconfirmed.
     */
    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            shutdownServicesWhenAdmissionsComplete();
        }
    }

    /**
     * Waits until this topology is closed and fully drained: no admission is setting up an
     * execution, no admitted run retains incomplete futures, every admitted task execution has exited,
     * and all framework services have accepted shutdown. This does not wait for their worker
     * threads to terminate. An incomplete or failed service shutdown cannot confirm quiescence.
     * Call {@link #close()} first. Without it this method waits out the timeout.
     *
     * <p>Task-execution exit is tracked separately from future completion: a task cancelled while
     * running completes its future immediately but may still be executing user code that ignores
     * interruption. Quiescence means both.
     *
     * <p>Validation order: argument checks run before the interrupt check, which runs before the
     * quiescence state check. A non-positive timeout performs a single check without waiting: the
     * call reports the topology's current state.
     *
     * @param timeout the maximum time to wait
     * @return {@code true} if the topology reached quiescence, or {@code false} on timeout
     * @throws NullPointerException if {@code timeout} is null
     * @throws InterruptedException if the calling thread is interrupted before or while waiting;
     *     the interrupt flag is cleared per Java interruption convention
     */
    public boolean awaitQuiescence(Duration timeout) throws InterruptedException {
        Objects.requireNonNull(timeout, "timeout cannot be null");
        long remainingNanos = Deadlines.saturatedNanos(timeout);
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
        if (remainingNanos <= 0) {
            quiescenceMonitor.enter();
            try {
                return quiescent.isSatisfied();
            } finally {
                quiescenceMonitor.leave();
            }
        }
        if (!quiescenceMonitor.enterWhen(quiescent, remainingNanos, TimeUnit.NANOSECONDS)) {
            return false;
        }
        quiescenceMonitor.leave();
        return true;
    }

    /**
     * Adds admissions still starting work and runs whose tracked futures have yet to settle.
     * A run can contribute to both counts during startup. Use {@link #awaitQuiescence(Duration)}
     * to confirm drain after closing.
     *
     * @return a count of admissions plus unsettled runs, which can overlap
     */
    public int inFlight() {
        return activeAdmissions.get() + activeBatches.get();
    }

    /**
     * Returns the live statistics of this runtime, also available after close.
     *
     * @return cumulative result counters for all configured operations and the fallback bucket
     * @throws IllegalStateException if no statistics, timing or lifecycle option was configured
     */
    public ParRuntimeStats stats() {
        if (statistics == null) {
            throw new IllegalStateException("statistics are disabled, call recordStats() on the builder");
        }
        return statistics;
    }

    /**
     * Returns this runtime's live measurements by scope kind, also available after close.
     *
     * @return lifecycle counts and durations, including calls that threw before returning a result
     * @throws IllegalStateException if {@link Builder#recordScopeLifecycleMetrics()} was not configured
     */
    public ScopeLifecycleMetrics scopeLifecycleMetrics() {
        if (lifecycle == null) {
            throw new IllegalStateException(
                    "scope lifecycle metrics are disabled, call recordScopeLifecycleMetrics() on the builder");
        }
        return lifecycle;
    }

    /**
     * Samples a diagnostic snapshot of the shutdown/drain state: whether shutdown has begun, how
     * many admissions are setting up work, how many admitted runs still retain incomplete futures,
     * and how many admitted runs still have a direct execution whose exit has not been confirmed (one
     * count per run, regardless of the number of its outstanding executions).
     *
     * <p>The four readings are independent samples of concurrent counters: the snapshot is a
     * diagnostic for explaining why {@link #awaitQuiescence(Duration)} has not completed, not a
     * linearizable state — it must not drive control flow, and it never replaces the quiescence
     * guarantee.
     *
     * @return a shallow immutable diagnostic snapshot
     */
    public ParRuntimeSnapshot snapshot() {
        return new ParRuntimeSnapshot(
                closed.get(), activeAdmissions.get(), activeBatches.get(), liveExecutionSignals.size());
    }

    /**
     * The runtime-owned executor that runs adopted members' closers, so a closer never runs on a
     * {@code runAll()} caller or on the thread that delivers deadlines. It is the deadline action
     * pool: it grows on demand, so a blocking closer occupies one of its threads and delays nothing
     * else. It rejects work after the runtime's services shut down, and a refused release then runs on
     * the thread that hands it over.
     */
    Executor releases() {
        return timeoutActionPool;
    }

    /** Runs one synchronous batch setup while this topology remains open. */
    <T> T whileOpen(Supplier<T> action) {
        checkNotNull(action, "action cannot be null");
        return whileOpen(ignored -> action.get(), (ignored, runtime) -> {});
    }

    /** The submitting thread can transfer one partial handoff out of the admission interval. */
    static final class Admission {
        private @Nullable Runnable cleanup;
        private @Nullable Recovery cancellationRecovery;
        final @Nullable Attempt attempt;

        Admission() {
            this(null);
        }

        Admission(@Nullable Attempt attempt) {
            this.attempt = attempt;
        }

        /** Isolate each recovery failure so later cleanup still runs. */
        void recover(Runnable action) {
            if (attempt != null) {
                attempt.recovering = true;
            }
            cleanupAfterFailure(action, attempt);
        }

        /** An adopted source can refuse its first exit listener and still need a retry. */
        void recoveryFailed(Throwable failure) {
            reportCleanupFailure(failure, attempt);
        }

        /** Observe only this action, including synchronous calls on descendant tokens. */
        void observeCancellation(CancellationTarget target, Runnable action) {
            if (attempt == null || attempt.recoveryFailed) {
                action.run();
                return;
            }
            if (cancellationRecovery == null) {
                try {
                    cancellationRecovery = Recovery.captureCaller();
                } catch (Throwable ignored) {
                    // Capturing the caller must never prevent the actual cancellation.
                    action.run();
                    return;
                }
            }
            Recovery observer = cancellationRecovery;
            try {
                target.observeCancellation(observer, action);
            } finally {
                if (observer.failed) {
                    attempt.recoveryFailed = true;
                }
            }
        }

        void recover(CancellationTarget target, Runnable action) {
            recover(() -> observeCancellation(target, action));
        }

        /** Retire the timer even if terminating the failed admission throws. */
        void retireStartup(CancellationToken token) {
            recover(token, token::cancelForStartupFailure);
            recover(token, token::releaseDeadline);
        }

        /** Attempt each cancellation in prefix order, including after a refusal. */
        void cancelPrepared(Iterable<? extends FailurePreservingFuture<?>> tasks) {
            for (FailurePreservingFuture<?> task : tasks) {
                cancelPrepared(task);
            }
        }

        void cancelPrepared(FailurePreservingFuture<?> task) {
            recover(task, () -> task.cancel(true));
        }

        void afterFailure(Runnable cleanup) {
            this.cleanup = cleanup;
        }
    }

    /** Release startup before any bounded wait, including when setup could not return a run. */
    <T> T whileOpen(Function<Admission, T> action, BiConsumer<T, ParRuntime> finishUndelivered) {
        return whileOpen(new Admission(), action, finishUndelivered);
    }

    <T> T whileOpen(Admission admission, Function<Admission, T> action, BiConsumer<T, ParRuntime> finishUndelivered) {
        checkNotNull(action, "action cannot be null");
        enterAdmission(admission.attempt);
        T result;
        try {
            if (admission.attempt != null) {
                admission.attempt.stage = ScopeLifecycleMetrics.Stage.STARTUP;
            }
            result = action.apply(admission);
        } catch (Throwable failure) {
            boolean last = activeAdmissions.decrementAndGet() == 0;
            if (admission.cleanup != null) {
                admission.recover(admission.cleanup);
            }
            if (last) {
                cleanupAfterFailure(
                        () -> shutdownServicesWhenAdmissionsComplete(false, null, admission.attempt),
                        admission.attempt);
            }
            throw failure;
        }
        if (activeAdmissions.decrementAndGet() == 0 && closed.get()) {
            shutdownServicesWhenAdmissionsComplete(
                    false, () -> finishUndelivered.accept(result, this), admission.attempt);
        }
        return result;
    }

    /** Run all cleanup steps even when an earlier one failed. Preserve the first throwable. */
    static void cleanupAfterFailure(Runnable cleanup) {
        cleanupAfterFailure(cleanup, null);
    }

    private static void cleanupAfterFailure(Runnable cleanup, @Nullable Attempt attempt) {
        try {
            cleanup.run();
        } catch (Throwable secondary) {
            reportCleanupFailure(secondary, attempt);
        }
    }

    /** A logging backend may inspect the exception synchronously. Give it only the type. */
    private static void reportCleanupFailure(Throwable failure, @Nullable Attempt attempt) {
        if (attempt != null) {
            attempt.recoveryFailed = true;
        }
        CancellationTarget.warnFailure(LOGGER, "Scope cleanup failed with", failure);
    }

    /** Capture only the wait outcomes so a queued log cannot retain the run or its results. */
    void warnCleanupTimeout(String name, boolean exited, boolean published) {
        announcements.deliver(() -> LOGGER.warn(
                "Cleanup budget exhausted for '{}'. At each check, exit confirmed={}, observations ready={}",
                name,
                exited,
                published));
    }

    /** The later count can be empty even when the execution wait timed out. */
    void warnIncompleteCleanup(String name, boolean exited, boolean published, Map<String, Integer> pending) {
        announcements.deliver(() -> LOGGER.warn(
                "Cleanup budget exhausted after failed handoff for '{}'. At each check, exit confirmed={}, "
                        + "observations ready={}. Unconfirmed executions {}",
                name,
                exited,
                published,
                pending));
    }

    private void enterAdmission(@Nullable Attempt attempt) {
        if (!closed.get()) {
            activeAdmissions.incrementAndGet();
            if (!closed.get()) return;
            // Close won between the two reads. The runtime cannot reopen after rollback.
            if (activeAdmissions.decrementAndGet() == 0) {
                shutdownServicesWhenAdmissionsComplete(false, null, attempt);
            }
        }
        throw new IllegalStateException("ParRuntime is closed");
    }

    private void shutdownServicesWhenAdmissionsComplete() {
        shutdownServicesWhenAdmissionsComplete(false, null, null);
    }

    private void shutdownServicesWhenAdmissionsComplete(
            boolean fromListener, @Nullable Runnable undelivered, @Nullable Attempt attempt) {
        if (closed.get()
                && activeAdmissions.get() == 0
                && activeBatches.get() == 0
                && shutdownClaimed.compareAndSet(false, true)) {
            // A successful start hands us a run. Its first shutdown error is the primary
            // STARTUP failure. Without a run the admission is already rolling back.
            if (attempt != null && undelivered == null) {
                attempt.recovering = true;
            }
            // Keep shutdown outside the monitor. A blocked or failed call must leave
            // zero-budget queries free to observe that shutdown is still unconfirmed.
            boolean timerStopped = false;
            boolean deadlinesStopped = false;
            try {
                timerService.shutdown();
                timerStopped = true;
                timeoutActionPool.shutdown();
                deadlinesStopped = true;
                announcements.close();
                quiescenceMonitor.enter();
                try {
                    servicesShutdown = true;
                } finally {
                    quiescenceMonitor.leave();
                }
            } catch (Throwable failure) {
                if (fromListener && !deadlinesStopped) {
                    warnShutdownFailure(failure, timerStopped ? null : shutdownActionsAfterTimerFailure());
                    announcements.close();
                    return;
                }
                if (!timerStopped) {
                    cleanupAfterFailure(timeoutActionPool::shutdown, attempt);
                }
                if (attempt != null && undelivered == null) {
                    attempt.recoveryFailed = true;
                }
                // The last admission has no result to deliver. Give its cleanup warning a
                // chance to reach the worker before retiring the diagnostic service.
                if (undelivered != null) {
                    cleanupAfterFailure(undelivered, attempt);
                }
                if (!deadlinesStopped) {
                    cleanupAfterFailure(announcements::close, attempt);
                }
                throw failure;
            }
        }
    }

    /** A completion listener can hand off only the type of a second failure. */
    private @Nullable String shutdownActionsAfterTimerFailure() {
        try {
            timeoutActionPool.shutdown();
            return null;
        } catch (Throwable secondary) {
            return secondary.getClass().getName();
        }
    }

    private void warnShutdownFailure(Throwable failure, @Nullable String actionFailureType) {
        String type = failure.getClass().getName();
        // Both warnings share the last available slot. A separate offer could lose the second.
        announcements.deliver(() -> {
            try {
                LOGGER.warn("Runtime service shutdown failed with {}", type);
            } finally {
                if (actionFailureType != null) {
                    // The announcements worker starts each record with a clear interrupt flag.
                    Thread.interrupted();
                    LOGGER.warn("Timeout action pool shutdown failed with {}", actionFailureType);
                }
            }
        });
    }

    /**
     * Registers one admission's lifecycle: keeps its futures referenced until every one reaches a
     * terminal state, then tracks its execution exit; see {@link #trackAdmission(ListenableFuture,
     * ExecutionExitTracker)}. An empty {@code results} retains nothing. Callers that already hold a
     * completion aggregate, such as the one returned by {@link ScopeJoin} over the same
     * futures, pass it to that overload instead of building a second aggregate here.
     */
    void trackAdmission(List<? extends ListenableFuture<?>> results, ExecutionExitTracker executionExit) {
        if (!results.isEmpty()) {
            retainUntilComplete(ScopeJoin.allSettled(results));
        }
        trackExecutions(executionExit.executionExit());
    }

    /**
     * Registers one admission's lifecycle: keeps {@code completion} referenced until it reaches a
     * terminal state, so service shutdown waits for it, then tracks {@code executionExit}, so
     * {@link #awaitQuiescence} waits for every execution to exit. Must be called inside {@link
     * #whileOpen}; see {@link #trackExecutions}.
     */
    void trackAdmission(ListenableFuture<?> completion, ExecutionExitTracker executionExit) {
        retainUntilComplete(completion);
        trackExecutions(executionExit.executionExit());
    }

    /** Keeps a completion aggregate referenced until it reaches a terminal state. */
    private void retainUntilComplete(ListenableFuture<?> completion) {
        activeBatches.incrementAndGet();
        completion.addListener(
                () -> {
                    activeBatches.decrementAndGet();
                    try {
                        shutdownServicesWhenAdmissionsComplete(true, null, null);
                    } catch (Throwable failure) {
                        // An Error escaping a direct listener would skip later completion listeners.
                        warnShutdownFailure(failure, null);
                    }
                },
                MoreExecutors.directExecutor());
    }

    /**
     * Tracks one submission's execution exit signal until every execution has exited. Task executions
     * outlive their futures when a cancellation wins mid-run, so quiescence cannot read execution exit
     * from the future drain alone. Must be called inside {@link #whileOpen}: after shutdown begins
     * and admissions drain, no new signal can appear, so {@link #awaitQuiescence} observing an
     * empty set is stable.
     */
    @SuppressWarnings("CollectionUndefinedEquality")
    void trackExecutions(ListenableFuture<@Nullable Void> signal) {
        if (signal.isDone()) return;
        liveExecutionSignals.add(signal);
        signal.addListener(
                () -> {
                    liveExecutionSignals.remove(signal);
                    quiescenceMonitor.enter();
                    quiescenceMonitor.leave();
                },
                MoreExecutors.directExecutor());
    }

    /** Scheduler adapter that keeps deadline detection separate from timeout actions. */
    ScheduledExecutorService timeoutScheduler() {
        return timeoutScheduler;
    }

    /** Starts a caller-local measurement only for runtimes that requested durations. */
    @Nullable
    ScopeTiming startTiming() {
        return statistics != null && statistics.timingsEnabled() ? new ScopeTiming() : null;
    }

    /** Returns the clock for root tokens. Child tokens inherit their parent's clock. */
    Ticker ticker() {
        return ticker;
    }

    private static final class DispatchingScheduledExecutorService extends AbstractExecutorService
            implements ScheduledExecutorService {
        private final ScheduledExecutorService scheduler;
        private final ExecutorService actions;
        private final ThreadFactory workers;
        private final Announcements announcements;

        private DispatchingScheduledExecutorService(
                ScheduledExecutorService scheduler,
                ExecutorService actions,
                ThreadFactory workers,
                Announcements announcements) {
            this.scheduler = scheduler;
            this.actions = actions;
            this.workers = workers;
            this.announcements = announcements;
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            checkNotNull(command, "deadline action cannot be null");
            return DeadlineDispatch.schedule(scheduler, () -> dispatch(command), announcements, delay, unit);
        }

        private void dispatch(Runnable alarm) {
            try {
                actions.execute(() -> runAlarm(alarm));
            } catch (RejectedExecutionException retired) {
                // Shutdown preserves accepted timers. A nested scope on another runtime can
                // outlive this pool, and a blocking abort must never occupy the timer thread.
                workers.newThread(alarm).start();
            }
        }

        private static void runAlarm(Runnable alarm) {
            try {
                alarm.run();
            } catch (RuntimeException | Error failure) {
                // Preserve abrupt worker exit and the runtime's uncaught exception handler.
                throw failure;
            } catch (Throwable checked) {
                // Java 8 pool workers wrap a checked failure in Error(cause), rendering the cause.
                CancellationTarget.warnFailure(LOGGER, "Deadline action failed with", checked);
            }
        }

        @Override
        public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit) {
            throw new UnsupportedOperationException("timeout scheduler only supports Runnable deadlines");
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) {
            throw new UnsupportedOperationException("timeout scheduler does not support periodic tasks");
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(
                Runnable command, long initialDelay, long delay, TimeUnit unit) {
            throw new UnsupportedOperationException("timeout scheduler does not support periodic tasks");
        }

        @Override
        public void execute(Runnable command) {
            if (scheduler.isShutdown()) throw new RejectedExecutionException("timer scheduler is shut down");
            actions.execute(command);
        }

        @Override
        public void shutdown() {
            throw new UnsupportedOperationException("timeout scheduler lifecycle is owned by ParRuntime");
        }

        @Override
        public List<Runnable> shutdownNow() {
            throw new UnsupportedOperationException("timeout scheduler lifecycle is owned by ParRuntime");
        }

        @Override
        public boolean isShutdown() {
            return scheduler.isShutdown();
        }

        @Override
        public boolean isTerminated() {
            return scheduler.isTerminated();
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
            return scheduler.awaitTermination(timeout, unit);
        }
    }

    /**
     * Mutable composition-root builder for an immutable {@link ParRuntime}. Register every logical
     * entry and optionally its default before calling {@link #build()}; registered executors remain
     * owned by the application.
     */
    public static final class Builder {
        private final Map<ParId, ExecutorService> executors = new LinkedHashMap<>();
        private @Nullable ParId defaultId;
        private @Nullable Ticker ticker;
        private @Nullable ScheduledExecutorService timeoutScheduler;
        private @Nullable Executor announcements;
        private @Nullable ImmutableSet<String> operations;
        private boolean timings;
        private boolean lifecycle;

        /**
         * Records attempts, exceptional exits and cleanup checks by scope kind. Also enables
         * result counts and timings. May be combined with {@link #recordStats(String...)}
         * and {@link #recordTimings()} in any order. Disabled by default.
         *
         * @return this builder
         * @throws IllegalStateException if lifecycle metrics were already configured
         */
        public Builder recordScopeLifecycleMetrics() {
            if (lifecycle) {
                throw new IllegalStateException("scope lifecycle metrics already configured");
            }
            lifecycle = true;
            return this;
        }

        /**
         * Enables cumulative timing of scopes, cleanup waits and observed tasks. Also enables
         * statistics with one fallback operation unless {@link #recordStats(String...)} specifies names.
         * The two options can be set in either order. Disabled by default.
         *
         * @return this builder
         * @throws IllegalStateException if this method was already called
         */
        public Builder recordTimings() {
            if (timings) {
                throw new IllegalStateException("timing already configured");
            }
            timings = true;
            return this;
        }

        /**
         * Enables cumulative result counts for each runtime built by this builder. With no names,
         * all calls share the {@code other} bucket within each scope kind. Supply a bounded set of
         * exact, case-sensitive batch and group names to count separately. All other names still
         * share {@code other}. Disabled by default.
         *
         * @param names operation names to distinguish
         * @return this builder
         * @throws NullPointerException if the array or any name is null
         * @throws IllegalArgumentException for blank, duplicate or reserved {@code other} names
         * @throws IllegalStateException if already configured
         */
        public Builder recordStats(String... names) {
            if (operations != null) {
                throw new IllegalStateException("statistics already configured");
            }
            Set<String> selected = new LinkedHashSet<>();
            selected.add(ParRuntimeStats.OTHER);
            for (String name : checkNotNull(names, "names cannot be null")) {
                checkArgument(
                        selected.add(Validation.requireName(name, "operation")),
                        "duplicate or reserved operation '%s'",
                        name);
            }
            operations = ImmutableSet.copyOf(selected);
            return this;
        }

        /**
         * Registers a logical entry with one exact executor object.
         *
         * <p>The id is only a build-time lookup and diagnostic label; it is validated once by
         * {@link ParId#of(String)}. Executor sharing is instead detected by object identity, so two
         * ids may intentionally use the same physical pool.
         *
         * @param id the logical entry id
         * @param executor the executor used by the entry
         * @return this builder
         * @throws NullPointerException if {@code id} or {@code executor} is null
         * @throws IllegalArgumentException if {@code id} is already registered
         */
        public Builder register(ParId id, ExecutorService executor) {
            checkNotNull(id, "id cannot be null");
            checkArgument(!executors.containsKey(id), "duplicate Par id '%s'", id);
            checkNotNull(executor, "executor cannot be null");
            executors.put(id, executor);
            return this;
        }

        /**
         * Sets the default registered entry.
         *
         * @param id the id that must be registered by build time
         * @return this builder with the default selected
         * @throws NullPointerException if {@code id} is null
         * @throws IllegalStateException if a default entry was already configured
         */
        public Builder defaultPar(ParId id) {
            Objects.requireNonNull(id, "id cannot be null");
            if (defaultId != null) throw new IllegalStateException("default Par already configured");
            defaultId = id;
            return this;
        }

        /** Test seam: the root clock domain. Package-private; not a supported public SPI. */
        @VisibleForTesting
        Builder ticker(Ticker ticker) {
            this.ticker = Objects.requireNonNull(ticker, "ticker cannot be null");
            return this;
        }

        /** Test seam: the deadline scheduler. Package-private; not a supported public SPI. */
        @VisibleForTesting
        Builder timeoutScheduler(ScheduledExecutorService scheduler) {
            this.timeoutScheduler = Objects.requireNonNull(scheduler, "scheduler cannot be null");
            return this;
        }

        /**
         * Test seam: the executor that delivers diagnostic log messages. Package-private; not a
         * supported public SPI.
         */
        @VisibleForTesting
        Builder announcements(Executor announcements) {
            this.announcements = checkNotNull(announcements, "announcements cannot be null");
            return this;
        }

        /**
         * Builds an immutable runtime without taking ownership of registered executors.
         *
         * <p>Starts the deadline timer before returning. Build at application startup, outside
         * request context. The timer disables TTL inheritance but can inherit ordinary
         * {@link InheritableThreadLocal} values. If the timer cannot start, construction fails.
         *
         * @return a runtime bound to the registered application-owned executors
         * @throws IllegalArgumentException if the configured default id is not registered, or a
         *     registered thread pool, including one behind a recognized TTL wrapper, uses {@link
         *     ThreadPoolExecutor.DiscardPolicy} or {@link ThreadPoolExecutor.DiscardOldestPolicy}
         */
        @MustBeClosed
        public ParRuntime build() {
            if (defaultId != null && !executors.containsKey(defaultId)) {
                throw new IllegalArgumentException("default Par is not registered: " + defaultId);
            }
            return new ParRuntime(this);
        }
    }
}
