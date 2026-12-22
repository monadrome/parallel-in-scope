package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.base.Ticker;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;

/**
 * Immutable resolved state for one multi-task unit — a {@code Par.map} batch or one task-group
 * member; never cached by a {@code Par} or {@code ParRuntime}.
 *
 * <p>Resolution is the only place where a {@link UnitSpec} becomes executable values: requested
 * parallelism is capped by task count, an explicit timeout uses the earlier of its own and any
 * parent deadline, and an inherited timeout resolves to the enclosing deadline (rejected when there
 * is none). Initial resolution creates a child token so cancellation propagates downward without
 * making child failure cancel its parent. Resizing a batch to its input snapshot reuses that token.
 */
final class MultiTaskContext {

    /** Process-local unit identities: observation identities only, never persisted. */
    private static final AtomicLong UNIT_SEQUENCE = new AtomicLong();

    private final TaskId.Unit unitId;
    private final String name;
    private final int taskCount;
    private final int requestedParallelism;
    private final @Nullable ExecutorIdentity executor;
    private final boolean timingsEnabled;
    private final long deadlineNanos;
    private final CancellationToken cancellationToken;
    private final @Nullable MultiTaskContext structuralParent;

    private MultiTaskContext(
            TaskId.Unit unitId,
            String name,
            int taskCount,
            int requestedParallelism,
            @Nullable ExecutorIdentity executor,
            boolean timingsEnabled,
            long deadlineNanos,
            CancellationToken cancellationToken,
            @Nullable MultiTaskContext structuralParent) {
        this.unitId = unitId;
        this.name = name;
        this.taskCount = taskCount;
        this.requestedParallelism = requestedParallelism;
        this.executor = executor;
        this.timingsEnabled = timingsEnabled;
        this.deadlineNanos = deadlineNanos;
        this.cancellationToken = cancellationToken;
        this.structuralParent = structuralParent;
    }

    /**
     * Returns this admission when the snapshot has the expected size. Otherwise only the task
     * count changes. The new count caps the original parallelism request without resolving a
     * new identity, executor, timing setting, deadline, token or parent.
     */
    MultiTaskContext forSnapshot(int count) {
        if (count == taskCount) {
            return this;
        }
        return new MultiTaskContext(
                unitId,
                name,
                count,
                requestedParallelism,
                executor,
                timingsEnabled,
                deadlineNanos,
                cancellationToken,
                structuralParent);
    }

    /**
     * Resolution parameters for one unit: everything {@link #resolve(Resolution)} needs beyond the
     * {@link UnitSpec}. Unset parent-dependent values default from the structural parent — the
     * cancellation parent to its token, the deadline ceiling to its deadline — so callers that nest
     * under an enclosing scoped task set only the parent. Setters are order-independent: explicitly
     * set values always win over inherited defaults.
     */
    static final class Resolution {
        private final UnitSpec spec;
        private final int taskCount;
        private @Nullable MultiTaskContext structuralParent;
        private @Nullable CancellationToken cancellationParent;
        private @Nullable Long deadlineCeilingNanos;
        private @Nullable Long resolutionTimeNanos;
        private @Nullable Ticker ticker;
        private @Nullable ScheduledExecutorService timeoutScheduler;
        private @Nullable Par par;

        private Resolution(UnitSpec spec, int taskCount) {
            this.spec = Objects.requireNonNull(spec, "spec cannot be null");
            this.taskCount = taskCount;
        }

        /** The structural parent used for nesting, graph edges, and inherited defaults. */
        Resolution structuralParent(@Nullable MultiTaskContext parent) {
            this.structuralParent = parent;
            return this;
        }

        /**
         * The cancellation parent, when it differs from the structural parent — a task-group member
         * takes the group token, which is not a graph parent.
         */
        Resolution cancellationParent(@Nullable CancellationToken parent) {
            this.cancellationParent = parent;
            return this;
        }

        /** The deadline ceiling, when it differs from the structural parent's deadline. */
        Resolution deadlineCeilingNanos(long ceilingNanos) {
            this.deadlineCeilingNanos = ceilingNanos;
            return this;
        }

        /** The resolution clock reading; defaults to the domain clock's reading at resolve time. */
        Resolution resolutionTimeNanos(long nowNanos) {
            this.resolutionTimeNanos = nowNanos;
            return this;
        }

        /**
         * The root clock domain: used only when the unit has no cancellation parent, because a
         * child token always inherits its parent's clock. Defaults to the system clock.
         */
        Resolution ticker(Ticker ticker) {
            this.ticker = ticker;
            return this;
        }

        /**
         * The deadline scheduler paired with the root clock domain — the same test seam's other
         * half. Used only for a root unit; a child token inherits its parent's scheduler together
         * with the clock.
         */
        Resolution timeoutScheduler(ScheduledExecutorService timeoutScheduler) {
            this.timeoutScheduler = timeoutScheduler;
            return this;
        }

        /** Supplies the executor identity for diagnostics and the runtime timing setting for this unit. */
        Resolution executor(Par par) {
            this.par = checkNotNull(par, "par cannot be null");
            return this;
        }

        /** The explicit cancellation parent, or the structural parent's token when none was set. */
        private @Nullable CancellationToken effectiveCancellationParent() {
            MultiTaskContext parent = structuralParent;
            return cancellationParent != null ? cancellationParent : parent == null ? null : parent.cancellationToken;
        }

        /** The explicit deadline ceiling, or the structural parent's deadline when none was set. */
        private long effectiveDeadlineCeilingNanos() {
            return deadlineCeilingNanos != null
                    ? deadlineCeilingNanos
                    : MultiTaskContext.deadlineCeilingFor(structuralParent);
        }

        /** The cancellation parent's clock, or the explicit/system root clock without a parent. */
        private Ticker domain(@Nullable CancellationToken cancellationParent) {
            return MultiTaskContext.domainFor(cancellationParent, ticker);
        }

        /** The explicit resolution reading, or the selected domain's current reading. */
        private long effectiveResolutionTimeNanos(Ticker domain) {
            return resolutionTimeNanos != null ? resolutionTimeNanos : domain.read();
        }
    }

    /** Starts a resolution for the given spec and task count. */
    static Resolution resolution(UnitSpec spec, int taskCount) {
        return new Resolution(spec, taskCount);
    }

    /** Returns the structural parent's deadline, or the no-deadline sentinel at the top level. */
    static long deadlineCeilingFor(@Nullable MultiTaskContext structuralParent) {
        return structuralParent == null ? Long.MAX_VALUE : structuralParent.deadlineNanos;
    }

    /** Returns the cancellation parent's domain, or the explicit/system root domain without one. */
    static Ticker domainFor(@Nullable CancellationToken cancellationParent, @Nullable Ticker rootTicker) {
        return cancellationParent != null
                ? cancellationParent.ticker()
                : rootTicker != null ? rootTicker : Ticker.systemTicker();
    }

    static @Nullable MultiTaskContext requireDeadlineSource(@Nullable Duration timeout, String remedy) {
        TaskExecutionContext currentTask = TaskExecutionContext.current();
        if (timeout == null && currentTask == null) {
            throw new IllegalArgumentException("no enclosing deadline to inherit; " + remedy);
        }
        return currentTask == null ? null : currentTask.multiTaskContext();
    }

    /**
     * Resolves one executable unit under the deadline, cancellation, and parallelism rules of this
     * class. Explicitly configured resolution parameters take precedence over inherited defaults.
     */
    static MultiTaskContext resolve(Resolution resolution) {
        UnitSpec spec = resolution.spec;
        Validation.requireNonNegative(resolution.taskCount, "taskCount");
        MultiTaskContext parent = resolution.structuralParent;
        if (spec.timeout() == null && parent == null && resolution.deadlineCeilingNanos == null) {
            throw new IllegalArgumentException("no enclosing deadline to inherit; call timeout(Duration)");
        }
        CancellationToken cancellationParent = resolution.effectiveCancellationParent();
        long deadlineCeiling = resolution.effectiveDeadlineCeilingNanos();
        Ticker domain = resolution.domain(cancellationParent);
        long resolutionTime = resolution.effectiveResolutionTimeNanos(domain);
        int requested = Validation.requirePositive(spec.requestedParallelism(), "requestedParallelism");
        long deadline = resolveDeadlineNanos(spec.timeout(), deadlineCeiling, resolutionTime);
        Par par = resolution.par;
        ParRuntimeStats stats = par == null ? null : par.runtime().statistics;
        return new MultiTaskContext(
                TaskId.unit(String.valueOf(UNIT_SEQUENCE.incrementAndGet())),
                spec.name(),
                resolution.taskCount,
                requested,
                par == null ? null : par.executorRuntime().identity(),
                stats != null && stats.timingsEnabled(),
                deadline,
                new CancellationToken(cancellationParent, deadline, domain, resolution.timeoutScheduler),
                parent);
    }

    /**
     * Resolves a deadline from an explicit timeout or an enclosing ceiling. An explicit timeout
     * expires at the earlier of its own deadline and the ceiling; a null timeout inherits the
     * ceiling verbatim, which is the only way to reach the {@link Long#MAX_VALUE} no-deadline
     * sentinel.
     */
    static long resolveDeadlineNanos(@Nullable Duration timeout, long ceilingNanos, long nowNanos) {
        if (timeout == null) {
            return ceilingNanos;
        }
        long timeoutNanos = Deadlines.saturatedNanos(timeout);
        long requestedDeadline = Math.min(Deadlines.after(nowNanos, timeoutNanos), Deadlines.LATEST_FINITE_DEADLINE);
        return Math.min(requestedDeadline, ceilingNanos);
    }

    /**
     * The logical unit name: batches use the options name; group members and combines use the key
     * name.
     */
    String name() {
        return name;
    }

    /** Stable identity for this unit instance, independent of its display name. */
    TaskId.Unit unitId() {
        return unitId;
    }

    int taskCount() {
        return taskCount;
    }

    int effectiveParallelism() {
        return Math.min(requestedParallelism, taskCount);
    }

    /** The registered executor or declared producer, absent for an unattributed source. */
    @Nullable
    ExecutorIdentity executor() {
        return executor;
    }

    /** The structural caller’s executor, absent for top-level admissions. */
    @Nullable
    ExecutorIdentity parentExecutor() {
        return structuralParent == null ? null : structuralParent.executor;
    }

    boolean timingsEnabled() {
        return timingsEnabled;
    }

    long deadlineNanos() {
        return deadlineNanos;
    }

    /** Returns a non-negative remaining timeout derived from the token's monotonic clock. */
    Duration remaining() {
        return cancellationToken.remaining();
    }

    CancellationToken cancellationToken() {
        return cancellationToken;
    }

    /**
     * The structural parent used for nesting and graph edges. Cancellation parentage may differ: a
     * task-group member's cancellation parent is the group token, carried inside {@link
     * #cancellationToken()}, not by this field.
     */
    @Nullable
    MultiTaskContext structuralParent() {
        return structuralParent;
    }
}
