package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;

import com.google.common.collect.Sets;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListenableScheduledFuture;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.errorprone.annotations.DoNotCall;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.RunnableScheduledFuture;
import org.jspecify.annotations.Nullable;

/**
 * The mutable declaration state behind one fluent group chain, shared by every stage object the
 * chain hands back.
 *
 * <p>Declarations are validated as they are made — before any run state exists — and the executions
 * stay owned by this draft until {@link #consume} moves them into the preparation kernel, which is
 * also where they are released on every failure path.
 *
 * <p>Not thread-safe by construction: it is usable only from its creating thread.
 */
final class GroupDraft {

    /** Migration guidance shared by the unconditionally unsupported scheduled-source overloads. */
    private static final String SCHEDULED_ADOPTION_MESSAGE = "ListenableScheduledFuture cannot be adopted;"
            + " use a ListenableFuture reference for a one-shot source"
            + " and keep periodic work outside the group";

    private static final String PERIODIC_ADOPTION_MESSAGE = "periodic scheduled futures cannot be adopted;"
            + " keep periodic work outside the group and structure each tick as its own group";

    private final ParRuntime owner;
    private final String name;
    private final @Nullable Duration timeout;
    private final Thread ownerThread = Thread.currentThread();
    private final List<MemberDecl> members = new ArrayList<>();
    private final Set<String> seenNames = new HashSet<>();
    private final Set<ListenableFuture<?>> adoptedSources = Sets.newIdentityHashSet();

    private @Nullable CombineDecl combine;
    private ScopeSettings settings = ScopeSettings.DEFAULTS;
    private int stage;

    GroupDraft(ParRuntime owner, String name, @Nullable Duration timeout) {
        this.owner = owner;
        this.name = name;
        this.timeout = timeout;
    }

    private <R> TaskGroupResult<R> runAll(int expectedStage) {
        ScopeTiming timing = owner.startTiming();
        return this.<R>consume(expectedStage).run(timing, ParRuntimeStats.Counts::record);
    }

    /** Own the adopted sources from consumption, including a refusal before startup. */
    private static final class GroupScope<R> extends AbstractScope<TaskGroupReport, TaskGroupResult<R>> {
        private final ParRuntime owner;
        private final TaskGroupDefinition definition;
        private final TaskGroupPreparation.RunBindings payloads;

        GroupScope(ParRuntime owner, TaskGroupDefinition definition, TaskGroupPreparation.RunBindings payloads) {
            super(owner, definition.name(), ParRuntimeStats.Kind.GROUP);
            this.owner = owner;
            this.definition = definition;
            this.payloads = payloads;
        }

        @Override
        ScopeExit<TaskGroupReport, TaskGroupResult<R>> start(ParRuntime.Admission admission) {
            return launch(admission).exit();
        }

        private TaskGroup<R> launch(ParRuntime.Admission admission) {
            return cast(owner.submitPreparedGroup(definition, payloads, admission));
        }

        @Override
        void abort(Throwable failure, ParRuntime.Admission admission) {
            payloads.discard(failure, admission);
        }

        /** Internal live-view tests stop at delivery and explicitly own the remaining lifetime. */
        TaskGroup<R> submit() {
            try {
                return owner.whileOpen(this::launch, TaskGroup::finishUndelivered);
            } catch (Throwable failure) {
                payloads.discard(failure);
                throw failure;
            }
        }
    }

    /**
     * One declared plain member: an execution the library runs on {@code par}, or an adopted source whose
     * optional {@code par} names the producer. The draft drops this declaration on submission.
     */
    private static final class MemberDecl {
        final @Nullable Par par;
        final TaskOptions options;
        final TaskKey<?> key;

        final @Nullable Callable<?> taskCode;
        final @Nullable AdoptedSource adopted;

        MemberDecl(TaskKey<?> key, Par par, TaskOptions options, Callable<?> taskCode) {
            this.key = key;
            this.par = par;
            this.options = options;
            this.taskCode = taskCode;
            this.adopted = null;
        }

        MemberDecl(TaskKey<?> key, @Nullable Par producer, AdoptedSource adopted) {
            this.key = key;
            this.par = producer;
            this.options = TaskOptions.inheritTimeout();
            this.taskCode = null;
            this.adopted = adopted;
        }
    }

    /** The draft drops the terminal combine declaration together with its members. */
    private static final class CombineDecl {
        final Par par;
        final TaskOptions options;
        final TaskKey<?> key;

        final Combiner<?, ?> combiner;

        CombineDecl(TaskKey<?> key, Par par, TaskOptions options, Combiner<?, ?> combiner) {
            this.key = key;
            this.par = par;
            this.options = options;
            this.combiner = combiner;
        }
    }

    private <T> Step addMember(
            int expectedStage, TaskKey<T> key, Par par, TaskOptions options, Callable<? extends T> taskCode) {
        checkCurrent(expectedStage);
        checkNotNull(key, "key cannot be null");
        checkNotNull(par, "par cannot be null");
        checkNotNull(options, "options cannot be null");
        checkNotNull(taskCode, "task code cannot be null");
        checkNameAvailable(key.name());
        checkPar(par);
        seenNames.add(key.name());
        members.add(new MemberDecl(key, par, options, taskCode));
        return new Step(this, advance());
    }

    private <T> Step addAdopted(int expectedStage, TaskKey<T> key, ListenableFuture<? extends T> source) {
        checkCurrent(expectedStage);
        return registerAdopted(expectedStage, key, null, source);
    }

    private <T> Step addAdopted(int expectedStage, TaskKey<T> key, Par producer, ListenableFuture<? extends T> source) {
        checkCurrent(expectedStage);
        return registerAdopted(expectedStage, key, checkNotNull(producer, "producer cannot be null"), source);
    }

    /** Callers have checked the owner and stage. A null producer means no executor attribution. */
    private <T> Step registerAdopted(
            int expectedStage, TaskKey<T> key, @Nullable Par producer, ListenableFuture<? extends T> source) {
        checkNotNull(key, "key cannot be null");
        checkNotNull(source, "source cannot be null");
        checkNameAvailable(key.name());
        if (producer != null) {
            checkPar(producer);
        }
        checkArgument(
                !adoptedSources.contains(source),
                "the future adopted as '%s' is already adopted by this group; adopt each future once",
                key.name());
        if (source instanceof RunnableScheduledFuture<?>) {
            if (((RunnableScheduledFuture<?>) source).isPeriodic()) {
                throw new UnsupportedOperationException(PERIODIC_ADOPTION_MESSAGE);
            }
            // The source can re-enter this declaration from isPeriodic().
            checkCurrent(expectedStage);
        }
        seenNames.add(key.name());
        adoptedSources.add(source);
        members.add(new MemberDecl(key, producer, new AdoptedSource(key.name(), source)));
        return new Step(this, advance());
    }

    private <R> Combined<R> setCombine(
            int expectedStage,
            TaskKey<R> key,
            Par par,
            TaskOptions options,
            Combiner<GroupValues, ? extends R> combiner) {
        checkCurrent(expectedStage);
        checkNotNull(key, "key cannot be null");
        checkNotNull(par, "par cannot be null");
        checkNotNull(options, "options cannot be null");
        checkNotNull(combiner, "combiner cannot be null");
        checkNameAvailable(key.name());
        checkPar(par);
        seenNames.add(key.name());
        combine = new CombineDecl(key, par, options, combiner);
        return new Combined<>(this, advance());
    }

    private void checkNameAvailable(String memberName) {
        Validation.requireName(memberName, "member name");
        checkArgument(!seenNames.contains(memberName), "duplicate name '%s'", memberName);
    }

    private void checkPar(Par par) {
        checkArgument(
                par.runtime() == owner,
                "Par '%s' does not belong to the ParRuntime that declared this group",
                par.id());
    }

    @SuppressWarnings("ReferenceEquality")
    private void checkCurrent(int expectedStage) {
        checkState(
                Thread.currentThread() == ownerThread, "a group draft may only be used on the thread that created it");
        checkState(
                stage == expectedStage,
                "this declaration stage is no longer current: the group was already advanced or submitted");
    }

    private int advance() {
        stage++;
        return stage;
    }

    /**
     * Freezes the declaration, moves the executions into the submission kernel, and submits. The draft
     * is consumed before freezing, so a failure here cannot be retried.
     */
    private <R> GroupScope<R> consume(int expectedStage) {
        checkCurrent(expectedStage);
        advance();
        return new GroupScope<>(owner, freeze(), takePayloads());
    }

    private <R> TaskGroup<R> submit(int expectedStage) {
        return this.<R>consume(expectedStage).submit();
    }

    private TaskGroupDefinition freeze() {
        List<TaskGroupDefinition.Slot> memberSlots = new ArrayList<>();
        for (MemberDecl member : members) {
            memberSlots.add(
                    member.adopted == null
                            ? new TaskGroupDefinition.Slot(member.key, checkNotNull(member.par), member.options)
                            : TaskGroupDefinition.Slot.adopted(member.key, member.par));
        }
        CombineDecl declaredCombine = combine;
        TaskGroupDefinition.Slot combineSlot = declaredCombine == null
                ? null
                : TaskGroupDefinition.Slot.combine(declaredCombine.key, declaredCombine.par, declaredCombine.options);
        return new TaskGroupDefinition(name, timeout, settings, memberSlots, combineSlot);
    }

    /**
     * Copies each execution into the one-shot carrier and detaches the declarations, so a submitted
     * draft retains neither the request closures nor the application inputs.
     */
    private TaskGroupPreparation.RunBindings takePayloads() {
        Callable<?>[] taskCodes = new Callable<?>[members.size()];
        AdoptedSource[] adopted = new AdoptedSource[members.size()];
        for (int index = 0; index < members.size(); index++) {
            MemberDecl member = members.get(index);
            taskCodes[index] = member.taskCode;
            adopted[index] = member.adopted;
        }
        adoptedSources.clear();
        CombineDecl combineDecl = combine;
        Combiner<?, ?> combiner = combineDecl == null ? null : combineDecl.combiner;
        // A stale stage may outlive the run. Neither group bindings nor task options belong to it.
        settings = ScopeSettings.DEFAULTS;
        members.clear();
        combine = null;
        return new TaskGroupPreparation.RunBindings(taskCodes, adopted, combiner);
    }

    @SuppressWarnings("unchecked")
    private static <R> TaskGroup<R> cast(TaskGroup<?> group) {
        return (TaskGroup<R>) group;
    }

    /** Stage one: identity, close grace, the first member, or an empty submission. */
    static final class Start implements GroupStart {
        private final GroupDraft draft;

        Start(GroupDraft draft) {
            this.draft = draft;
        }

        @Override
        public <T> Step par(TaskKey<T> key, Par par, Callable<? extends T> taskCode) {
            return par(key, par, TaskOptions.inheritTimeout(), taskCode);
        }

        @Override
        public <T> Step par(TaskKey<T> key, Par par, TaskOptions options, Callable<? extends T> taskCode) {
            return draft.addMember(0, key, par, options, taskCode);
        }

        @Override
        public <T> Step adopt(TaskKey<T> key, ListenableFuture<? extends T> source) {
            return draft.addAdopted(0, key, source);
        }

        @Override
        @Deprecated
        @DoNotCall(
                "scheduled sources are rejected; use a ListenableFuture reference only for a one-shot source; keep periodic work outside the group")
        public <T> Step adopt(TaskKey<T> key, ListenableScheduledFuture<? extends T> source) {
            throw new UnsupportedOperationException(SCHEDULED_ADOPTION_MESSAGE);
        }

        @Override
        public <T> Step adopt(TaskKey<T> key, Par producer, ListenableFuture<? extends T> source) {
            return draft.addAdopted(0, key, producer, source);
        }

        @Override
        @Deprecated
        @DoNotCall(
                "scheduled sources are rejected; use a ListenableFuture reference only for a one-shot source; keep periodic work outside the group")
        public <T> Step adopt(TaskKey<T> key, Par producer, ListenableScheduledFuture<? extends T> source) {
            throw new UnsupportedOperationException(SCHEDULED_ADOPTION_MESSAGE);
        }

        private ScopeSettings currentSettings() {
            draft.checkCurrent(0);
            return draft.settings;
        }

        private Start update(ScopeSettings settings) {
            draft.settings = settings;
            return this;
        }

        @Override
        @CanIgnoreReturnValue
        public <T> Start binding(ScopeLocal<T> key, T value) {
            return update(currentSettings().binding(key, value));
        }

        @Override
        @CanIgnoreReturnValue
        public Start inheritAll() {
            return update(currentSettings().inheritAll());
        }

        @Override
        @CanIgnoreReturnValue
        public Start inheritNone() {
            return update(currentSettings().inheritNone());
        }

        @Override
        @CanIgnoreReturnValue
        public Start inheritOnly(ScopeLocal<?>... keys) {
            return update(currentSettings().inheritOnly(keys));
        }

        @Override
        @CanIgnoreReturnValue
        public Start inheritExcept(ScopeLocal<?>... keys) {
            return update(currentSettings().inheritExcept(keys));
        }

        @Override
        @CanIgnoreReturnValue
        public Start baseContext(ScopeContext context) {
            return update(currentSettings().baseContext(context));
        }

        @Override
        @CanIgnoreReturnValue
        public Start revokeBindingsOnClose() {
            return update(currentSettings().revokeBindingsOnClose());
        }

        @Override
        @CanIgnoreReturnValue
        public Start closeGrace(Duration grace) {
            return update(currentSettings().closeGrace(grace));
        }

        @Override
        @CanIgnoreReturnValue
        public Start cancelOn(ListenableFuture<?> signal) {
            return update(currentSettings().cancelOn(signal));
        }

        @Override
        @CanIgnoreReturnValue
        public Start joinPolicy(JoinPolicy joinPolicy) {
            return update(currentSettings().joinPolicy(joinPolicy));
        }

        @Override
        public TaskGroupResult<Void> runAll() {
            return draft.runAll(0);
        }

        TaskGroup<Void> submitAll() {
            return draft.submit(0);
        }
    }

    /** Every later stage: more members, one optional terminal combine, or submission. */
    static final class Step implements GroupStep {
        private final GroupDraft draft;
        private final int expectedStage;

        Step(GroupDraft draft, int expectedStage) {
            this.draft = draft;
            this.expectedStage = expectedStage;
        }

        @Override
        public <T> Step par(TaskKey<T> key, Par par, Callable<? extends T> taskCode) {
            return par(key, par, TaskOptions.inheritTimeout(), taskCode);
        }

        @Override
        public <T> Step par(TaskKey<T> key, Par par, TaskOptions options, Callable<? extends T> taskCode) {
            return draft.addMember(expectedStage, key, par, options, taskCode);
        }

        @Override
        public <T> Step adopt(TaskKey<T> key, ListenableFuture<? extends T> source) {
            return draft.addAdopted(expectedStage, key, source);
        }

        @Override
        @Deprecated
        @DoNotCall(
                "scheduled sources are rejected; use a ListenableFuture reference only for a one-shot source; keep periodic work outside the group")
        public <T> Step adopt(TaskKey<T> key, ListenableScheduledFuture<? extends T> source) {
            throw new UnsupportedOperationException(SCHEDULED_ADOPTION_MESSAGE);
        }

        @Override
        public <T> Step adopt(TaskKey<T> key, Par producer, ListenableFuture<? extends T> source) {
            return draft.addAdopted(expectedStage, key, producer, source);
        }

        @Override
        @Deprecated
        @DoNotCall(
                "scheduled sources are rejected; use a ListenableFuture reference only for a one-shot source; keep periodic work outside the group")
        public <T> Step adopt(TaskKey<T> key, Par producer, ListenableScheduledFuture<? extends T> source) {
            throw new UnsupportedOperationException(SCHEDULED_ADOPTION_MESSAGE);
        }

        @Override
        public <R> Combined<R> combine(TaskKey<R> key, Par par, Combiner<GroupValues, ? extends R> combiner) {
            return combine(key, par, TaskOptions.inheritTimeout(), combiner);
        }

        @Override
        public <R> Combined<R> combine(
                TaskKey<R> key, Par par, TaskOptions options, Combiner<GroupValues, ? extends R> combiner) {
            return draft.setCombine(expectedStage, key, par, options, combiner);
        }

        @Override
        public <R> Combined<R> combineValues(TaskKey<R> key, Par par, Combiner<GroupValues, ? extends R> combiner) {
            return combine(key, par, combiner);
        }

        @Override
        public <R> Combined<R> combineValues(
                TaskKey<R> key, Par par, TaskOptions options, Combiner<GroupValues, ? extends R> combiner) {
            return combine(key, par, options, combiner);
        }

        @Override
        public TaskGroupResult<Void> runAll() {
            return draft.runAll(expectedStage);
        }

        TaskGroup<Void> submitAll() {
            return draft.submit(expectedStage);
        }
    }

    /** Final stage: the combine is declared, so only submission remains. */
    static final class Combined<R> implements CombinedGroupStep<R> {
        private final GroupDraft draft;
        private final int expectedStage;

        Combined(GroupDraft draft, int expectedStage) {
            this.draft = draft;
            this.expectedStage = expectedStage;
        }

        @Override
        public TaskGroupResult<R> runAll() {
            return draft.runAll(expectedStage);
        }

        TaskGroup<R> submitAll() {
            return draft.submit(expectedStage);
        }
    }
}
