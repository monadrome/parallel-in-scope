package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Ticker;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterables;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import io.github.monadrome.parallelinscope.TaskGroup.MemberState;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import org.jspecify.annotations.Nullable;

/** Builds one complete group before any user task can run. Only this phase owns a partial registry. */
final class TaskGroupPreparation {
    private final RunBindings payloads;
    private final @Nullable MultiTaskContext structuralParent;
    private final ActiveBindings groupContext;
    private final BindingLifetime bindingLifetime;
    private final CancellationToken groupToken;
    private final long groupDeadline;
    private final long deadlineNow;
    private final long start;
    private final ExecutionExitTracker executionExit;

    private TaskGroupPreparation(
            RunBindings payloads,
            @Nullable MultiTaskContext structuralParent,
            ActiveBindings groupContext,
            BindingLifetime bindingLifetime,
            CancellationToken groupToken,
            long groupDeadline,
            long deadlineNow,
            long start,
            ExecutionExitTracker executionExit) {
        this.payloads = payloads;
        this.structuralParent = structuralParent;
        this.groupContext = groupContext;
        this.bindingLifetime = bindingLifetime;
        this.groupToken = groupToken;
        this.groupDeadline = groupDeadline;
        this.deadlineNow = deadlineNow;
        this.start = start;
        this.executionExit = executionExit;
    }

    /** Resolves one slot under the group's cancellation parent and deadline ceiling. */
    private MultiTaskContext resolveUnit(TaskGroupDefinition.Slot slot) {
        MultiTaskContext.Resolution resolution = MultiTaskContext.resolution(slot.options.spec(slot.name), 1)
                .structuralParent(structuralParent)
                .cancellationParent(groupToken)
                .deadlineCeilingNanos(groupDeadline)
                .resolutionTimeNanos(deadlineNow);
        Par par = slot.par;
        if (par != null) {
            resolution.executor(par);
        }
        return MultiTaskContext.resolve(resolution);
    }

    /** Registers the unit's execution-exit slot before creating its submission-time context. */
    private TaskExecutionContext taskContext(MultiTaskContext unit) {
        return new TaskExecutionContext(unit, 0, start, executionExit.register(unit));
    }

    /** Prepares one adopted or library-executed member without submitting user code. */
    private MemberState prepareMember(TaskGroupDefinition.Slot slot, int index) {
        MultiTaskContext unit = resolveUnit(slot);
        if (slot.adopted) {
            TaskExecutionContext taskContext = taskContext(unit);
            AdoptedSource adopted = payloads.adoptedAt(index);
            adopted.attach(taskContext);
            return MemberState.adopted(slot.key, taskContext, adopted);
        }
        Par runPar = slot.runPar();
        TaskExecutionContext taskContext = taskContext(unit);
        Callable<Object> taskCode = payloads.takeCallable(index);
        ExecutionPhaseHintFuture<Object> future = TaskSubmissions.prepare(
                taskContext, slot.options.resolveContext(groupContext, bindingLifetime), taskCode);
        return MemberState.prepared(
                slot.key, taskContext, future, runPar.executorRuntime().submissionExecutor());
    }

    /** Prepares the deferred terminal combine over the already-prepared member registry. */
    private MemberState prepareTerminalCombine(TaskGroupDefinition.Slot combineSlot, Map<String, MemberState> states) {
        Par par = combineSlot.runPar();
        MultiTaskContext unit = resolveUnit(combineSlot);
        TaskExecutionContext taskContext = taskContext(unit);
        Combiner<Object, Object> combiner = castCombiner(payloads.takeCombiner());
        Callable<Object> taskCode = () -> assembleTerminal(combiner, states);
        ExecutionPhaseHintFuture<Object> future = TaskSubmissions.prepare(
                taskContext, combineSlot.options.resolveContext(groupContext, bindingLifetime), taskCode);
        if (par.executorRuntime().threadPoolBacked()) {
            future.forbidInlineExecution();
        }
        return MemberState.prepared(
                combineSlot.key, taskContext, future, par.executorRuntime().submissionExecutor());
    }

    /**
     * Prepares one complete run inside a single {@link ParRuntime#whileOpen} admission. Resolves
     * nesting, deadline, and TTL context from the calling thread and takes ownership of this run's
     * executions from {@code payloads}. No execution executes until preparation succeeds.
     *
     * <p>The terminal combine's execution is wrapped to receive the assembled member values. On any
     * preparation failure cancel the prepared futures, abandon the remaining payloads and
     * track attached sources until they settle. No member callable runs on this path.
     *
     * <p>The runtime records the caller's dependencies on member and terminal executors together,
     * only after preparation succeeds for the entire group.
     */
    static TaskGroup<?> prepare(ParRuntime env, TaskGroupDefinition definition, RunBindings payloads) {
        MultiTaskContext structuralParent = MultiTaskContext.requireDeadlineSource(
                definition.timeout(), "call group(String, Duration) with an explicit timeout");
        long start = System.nanoTime();
        Duration groupTimeout = definition.timeout();
        Ticker domain = MultiTaskContext.domainFor(
                structuralParent == null ? null : structuralParent.cancellationToken(), env.ticker());
        long deadlineNow = domain.read();
        long groupDeadline = MultiTaskContext.resolveDeadlineNanos(
                groupTimeout, MultiTaskContext.deadlineCeilingFor(structuralParent), deadlineNow);
        boolean empty = definition.members().isEmpty() && definition.combineSlot() == null;
        CancellationToken groupToken = new CancellationToken(
                structuralParent == null || empty ? null : structuralParent.cancellationToken(),
                groupDeadline,
                domain,
                structuralParent == null
                        ? env.timeoutScheduler()
                        : structuralParent.cancellationToken().timeoutScheduler());
        ExecutionExitTracker executionExit =
                ExecutionExitTracker.create(definition.members().size() + (definition.combineSlot() == null ? 0 : 1));
        BindingLifetime bindingLifetime = definition.openBindings();
        Map<String, MemberState> states = new LinkedHashMap<>();
        MemberState terminal = null;
        int memberIndex = 0;
        TaskGroup<Object> group;
        try {
            TaskGroupPreparation preparation = new TaskGroupPreparation(
                    payloads,
                    structuralParent,
                    definition.resolveContext(bindingLifetime),
                    bindingLifetime,
                    groupToken,
                    groupDeadline,
                    deadlineNow,
                    start,
                    executionExit);
            for (TaskGroupDefinition.Slot slot : definition.members()) {
                states.put(slot.name, preparation.prepareMember(slot, memberIndex++));
            }
            TaskGroupDefinition.Slot combineSlot = definition.combineSlot();
            if (combineSlot != null) {
                terminal = preparation.prepareTerminalCombine(combineSlot, states);
            }
            group = new TaskGroup<>(
                    definition.name(),
                    start,
                    groupDeadline,
                    groupToken,
                    states,
                    terminal,
                    executionExit,
                    definition.closeGrace(),
                    definition.joinPolicy(),
                    bindingLifetime);
            group.register(env, structuralParent);
        } catch (Throwable failure) {
            ParRuntime.retireStartup(groupToken, failure);
            cancelPrepared(states, terminal, failure);
            payloads.discard(failure);
            ParRuntime.cleanupAfterFailure(failure, () -> trackAbandonedSources(env, states));
            bindingLifetime.close();
            throw failure;
        }
        return group;
    }

    /** Only attached sources can outlive preparation. The full tracker may have unregistered slots. */
    private static void trackAbandonedSources(ParRuntime runtime, Map<String, MemberState> states) {
        List<ListenableFuture<?>> exits = new ArrayList<>();
        for (MemberState member : states.values()) {
            if (member.adopted != null) {
                exits.add(com.google.common.base.Verify.verifyNotNull(member.context.executionRecord())
                        .terminal());
            }
        }
        if (!exits.isEmpty()) {
            runtime.trackExecutions(Futures.whenAllComplete(exits).call(() -> null, directExecutor()));
        }
    }

    /** Cancels every future created before a preparation failure, including a prepared terminal. */
    private static void cancelPrepared(
            Map<String, MemberState> states, @Nullable MemberState terminal, Throwable failure) {
        ParRuntime.cancelPrepared(Iterables.transform(states.values(), member -> member.future), failure);
        if (terminal != null) {
            ParRuntime.cleanupAfterFailure(failure, () -> terminal.future.cancel(true));
        }
    }

    /**
     * Assembles the terminal combine's input from the frozen member registry and applies the execution.
     *
     * <p>The combine runs only after every member succeeded, so each member future is already
     * settled; anything else is a framework invariant violation rather than user input.
     */
    private static @Nullable Object assembleTerminal(Combiner<Object, Object> combiner, Map<String, MemberState> states)
            throws Exception {
        GroupValues values = memberValues(states);
        return combiner.apply(values);
    }

    private static GroupValues memberValues(Map<String, MemberState> states) {
        ImmutableList.Builder<String> names = ImmutableList.builder();

        ImmutableList.Builder<TaskKey<?>> keys = ImmutableList.builder();
        List<@Nullable Object> collected = new ArrayList<>(states.size());
        for (MemberState member : states.values()) {
            names.add(member.name);

            keys.add(member.key);
            collected.add(TaskGroup.settledValue(member));
        }
        return GroupValues.of(names.build(), keys.build(), collected);
    }

    /**
     * The one-shot payload carrier handed from the declaration draft to the preparation kernel:
     * lives only until each prepared task adopts its execution, clearing its slot on every take, and is
     * cleared wholesale on any failure path so a rejected submission retains no user closure.
     */
    static final class RunBindings {
        private final @Nullable Callable<?>[] taskCodes;
        private final @Nullable AdoptedSource[] adoptedSources;
        private @Nullable Combiner<?, ?> combiner;

        RunBindings(
                @Nullable Callable<?>[] taskCodes,
                @Nullable AdoptedSource[] adoptedSources,
                @Nullable Combiner<?, ?> combiner) {
            this.taskCodes = taskCodes;
            this.adoptedSources = adoptedSources;
            this.combiner = combiner;
        }

        /**
         * The adopted source of one member. Unlike an execution it stays in this carrier, so {@link
         * #discard(Throwable)} can still abandon it if admission fails after preparation took it.
         */
        AdoptedSource adoptedAt(int memberIndex) {
            return com.google.common.base.Verify.verifyNotNull(
                    adoptedSources[memberIndex], "member %s has no adopted source", memberIndex);
        }

        /** Moves one member's callable out: the slot is cleared before the execution is returned. */
        @SuppressWarnings("unchecked")
        Callable<Object> takeCallable(int memberIndex) {
            Callable<Object> taskCode = (Callable<Object>) taskCodes[memberIndex];
            taskCodes[memberIndex] = null;
            return taskCode;
        }

        /** Moves the combiner out: the slot is cleared before the execution is returned. */
        @Nullable
        Combiner<?, ?> takeCombiner() {
            Combiner<?, ?> taken = combiner;
            combiner = null;
            return taken;
        }

        /** Releases every remaining payload and preserves the original admission failure. */
        void discard(Throwable failure) {
            Arrays.fill(taskCodes, null);
            combiner = null;
            for (AdoptedSource source : adoptedSources) {
                if (source != null) {
                    ParRuntime.cleanupAfterFailure(failure, () -> source.abandon(failure));
                }
            }
        }

        /** Package-private probe for ownership tests. */
        @VisibleForTesting
        boolean taskSlotCleared(int memberIndex) {
            return taskCodes[memberIndex] == null;
        }

        /** Package-private probe for ownership tests. */
        @VisibleForTesting
        boolean combineSlotCleared() {
            return combiner == null;
        }
    }

    /** Re-asserts the combiner's two-parameter shape after the declaration layer erased it. */
    @SuppressWarnings("unchecked")
    private static Combiner<Object, Object> castCombiner(@Nullable Combiner<?, ?> combiner) {
        return (Combiner<Object, Object>) checkNotNull(combiner, "combiner cannot be null");
    }
}
