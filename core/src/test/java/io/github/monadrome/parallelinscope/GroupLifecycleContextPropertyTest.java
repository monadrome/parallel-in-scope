package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Properties of {@code design/task-group-lifecycle.md}. */
class GroupLifecycleContextPropertyTest {
    private static List<Arguments> batchRuns() {
        List<Arguments> runs = new ArrayList<>();
        for (int size = 1; size <= 4; size++) {
            runs.add(Arguments.of("batch", size, size));
            runs.add(Arguments.of("combine", size, size));
            for (int quorum = 1; quorum <= size; quorum++) {
                runs.add(Arguments.of("race", size, quorum));
            }
        }
        return runs;
    }

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @MethodSource("batchRuns")
    void refillAndTerminalUseTheAdmissionInputsOnAnUnrelatedCompletingTask(String mode, int size, int winners)
            throws Exception {
        try (ContextReplayFixture fixture = new ContextReplayFixture()) {
            List<Integer> items = new ArrayList<>();
            for (int index = 1; index <= size; index++) {
                items.add(index);
            }
            BlockingQueue<Runnable> commands = new LinkedBlockingQueue<>();
            ExecutorService capture = new ForwardingExecutorService() {
                @Override
                protected ExecutorService delegate() {
                    return fixture.inline;
                }

                @Override
                public void execute(Runnable command) {
                    commands.add(command);
                }
            };
            ParId slot = ParId.of("slot");
            SettableFuture<Object> cancel = SettableFuture.create();
            try (ParRuntime scopes =
                    ParRuntime.builder().register(slot, capture).build()) {
                Par batch = scopes.par(slot);
                List<String> seen = new ArrayList<>();
                Future<List<String>> result = fixture.worker.submit(() -> {
                    MappedBatch<String> work = batch.batch("items", ContextReplayFixture.LIMIT)
                            .parallelism(1)
                            .binding(ContextReplayFixture.TENANT, "admitted")
                            .cancelOn(cancel)
                            .map(items, i -> {
                                seen.add(i + "-" + ContextReplayFixture.TENANT.get());
                                return ContextReplayFixture.TENANT.get();
                            });
                    if (mode.equals("race")) {
                        return work.raceK(winners).winnerValuesOrThrow();
                    }
                    if (mode.equals("combine")) {
                        return verifyNotNull(work.combine(batch, values -> {
                                    seen.add("terminal-" + ContextReplayFixture.TENANT.get());
                                    return values;
                                })
                                .runAll()
                                .terminalValueOrThrow());
                    }
                    return work.runAll().valuesOrThrow();
                });
                int count = winners + (mode.equals("combine") ? 1 : 0);
                List<String> expected = new ArrayList<>();
                for (int step = 0; step < count; step++) {
                    Runnable command = verifyNotNull(commands.poll(2, TimeUnit.SECONDS));
                    String caller = "caller-" + step;
                    assertEquals(
                            caller,
                            fixture.par
                                    .submit(
                                            "release",
                                            () -> {
                                                TaskExecutionContext task = TaskExecutionContext.current();
                                                command.run();
                                                assertSame(task, TaskExecutionContext.current());
                                                return ContextReplayFixture.TENANT.get();
                                            },
                                            TaskOptions.timeout(ContextReplayFixture.LIMIT)
                                                    .binding(ContextReplayFixture.TENANT, caller))
                                    .get(2, TimeUnit.SECONDS));
                    expected.add((step == size ? "terminal" : Integer.toString(step + 1)) + "-admitted");
                }
                assertEquals(expected, seen);
                assertEquals(java.util.Collections.nCopies(winners, "admitted"), result.get(3, TimeUnit.SECONDS));
            } finally {
                cancel.set("done");
            }
        }
    }

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @ValueSource(strings = {"inherit", "shadow", "omit"})
    void aNestedFailureAndAnExpiredEntryBothRestoreTheOuterStack(String input) throws Exception {
        try (ContextReplayFixture fixture = new ContextReplayFixture()) {
            IllegalStateException failure = new IllegalStateException("business");
            AtomicInteger entered = new AtomicInteger();
            List<String> trace = new ArrayList<>();
            TaskFuture<String> parent = fixture.par.submit(
                    "parent",
                    () -> {
                        TaskExecutionContext outer = TaskExecutionContext.current();
                        TaskOptions options = TaskOptions.inheritTimeout();
                        if (input.equals("shadow")) {
                            options = options.binding(ContextReplayFixture.TENANT, "child");
                        } else if (input.equals("omit")) {
                            options = options.inheritNone();
                        }
                        TaskGroupResult<Void> result = fixture.runtime
                                .groupInheriting("inner")
                                .par(ContextReplayFixture.READ, fixture.par, options, () -> {
                                    TaskExecutionContext child = TaskExecutionContext.current();
                                    trace.add(ContextReplayFixture.TENANT.find().orElse("-"));
                                    try {
                                        return fixture.par
                                                .batchInheriting("items")
                                                .binding(ContextReplayFixture.TENANT, "batch")
                                                .<Integer, String>map(List.of(1), i -> {
                                                    TaskExecutionContext item = TaskExecutionContext.current();
                                                    trace.add(ContextReplayFixture.TENANT.get());
                                                    ManualClock late = new ManualClock();
                                                    MultiTaskContext unit =
                                                            MultiTaskContext.resolve(MultiTaskContext.resolution(
                                                                            BatchOptions.timeout(
                                                                                            "expired",
                                                                                            ContextReplayFixture.LIMIT)
                                                                                    .spec(),
                                                                            1)
                                                                    .ticker(late.ticker())
                                                                    .timeoutScheduler(late.scheduler()));
                                                    late.advanceWithoutFiring(ContextReplayFixture.LIMIT);
                                                    TaskExecutionContext expired =
                                                            new TaskExecutionContext(unit, 0, System.nanoTime());
                                                    ScopedCallable<Integer> call = new ScopedCallable<>(
                                                            expired,
                                                            ResolvedBindings.of(ScopeContext.empty()
                                                                    .with(ContextReplayFixture.TENANT, "expired")),
                                                            entered::incrementAndGet);
                                                    assertThrows(CancellationException.class, call::call);
                                                    assertTrue(call.delegateReleased());
                                                    assertSame(item, TaskExecutionContext.current());
                                                    trace.add(ContextReplayFixture.TENANT.get());
                                                    throw failure;
                                                })
                                                .runAll()
                                                .valuesOrThrow()
                                                .get(0);
                                    } finally {
                                        assertSame(child, TaskExecutionContext.current());
                                        trace.add(ContextReplayFixture.TENANT
                                                .find()
                                                .orElse("-"));
                                    }
                                })
                                .runAll();
                        assertSame(
                                failure,
                                result.resultOf(ContextReplayFixture.READ).throwable());
                        assertSame(outer, TaskExecutionContext.current());
                        return ContextReplayFixture.TENANT.get();
                    },
                    TaskOptions.timeout(ContextReplayFixture.LIMIT).binding(ContextReplayFixture.TENANT, "parent"));
            assertEquals("parent", parent.get(2, TimeUnit.SECONDS));
            String expected = input.equals("inherit") ? "parent" : input.equals("shadow") ? "child" : "-";
            assertEquals(List.of(expected, "batch", "batch", expected), trace);
            assertEquals(0, entered.get());
            assertNull(TaskExecutionContext.current());
            assertTrue(ContextReplayFixture.TENANT.find().isEmpty());
        }
    }

    enum Origin {
        REQUEST,
        CHECKPOINT,
        CHILD_FAILURE
    }

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @EnumSource(Origin.class)
    void filteringInputsCannotChangeTheStructuralParentOrAncestorCancellation(Origin origin) {
        try (GroupScheduleFixture fixture = new GroupScheduleFixture()) {
            TransmittableThreadLocal<String> ttl = new TransmittableThreadLocal<>();
            try {
                for (int choice = 0; choice < 3; choice++) {
                    int filter = choice;
                    SettableFuture<String> request = SettableFuture.create();
                    SettableFuture<String> pending = SettableFuture.create();
                    SettableFuture<String> trigger = SettableFuture.create();
                    IllegalStateException failure = new IllegalStateException("child");
                    List<TaskGroupResult<Void>> observed = new ArrayList<>();
                    List<String> restored = new ArrayList<>();
                    List<String> facts = new ArrayList<>();
                    ttl.set("legacy");
                    long due = fixture.clock.read() + GroupScheduleFixture.LIMIT.toNanos();
                    TaskGroupResult<Void> outer = fixture.runtime
                            .group("outer", GroupScheduleFixture.LIMIT)
                            .binding(GroupScheduleFixture.USER, "parent")
                            .cancelOn(request)
                            .par(GroupScheduleFixture.FIRST, fixture.direct, () -> {
                                TaskExecutionContext parent = verifyNotNull(TaskExecutionContext.current());
                                GroupDraft.Start start = fixture.runtime.groupDraftInheriting("child");
                                if (filter == 1) {
                                    start.inheritExcept(GroupScheduleFixture.USER);
                                } else if (filter == 2) {
                                    start.baseContext(ScopeContext.empty());
                                }
                                try (TaskGroup<Void> child = start.par(
                                                GroupScheduleFixture.FIRST, fixture.direct, () -> {
                                                    MultiTaskContext unit = verifyNotNull(
                                                                    TaskExecutionContext.current())
                                                            .multiTaskContext();
                                                    assertSame(parent.multiTaskContext(), unit.structuralParent());
                                                    assertEquals(due, unit.deadlineNanos());
                                                    facts.add(GroupScheduleFixture.USER
                                                                    .find()
                                                                    .orElse("-") + "/" + ttl.get());
                                                    return "ok";
                                                })
                                        .adopt(GroupScheduleFixture.SECOND, trigger)
                                        .adopt(GroupScheduleFixture.SOURCE, pending)
                                        .submitAll()) {
                                    assertFalse(child.convergenceFuture().isDone());
                                    assertEquals(1, fixture.clock.pendingHandles());
                                    if (origin == Origin.CHECKPOINT) {
                                        fixture.clock.advanceWithoutFiring(GroupScheduleFixture.LIMIT);
                                        assertThrows(
                                                java.util.concurrent.CancellationException.class,
                                                Checkpoints::checkpoint);
                                        assertFalse(child.convergenceFuture().isDone());
                                        assertFalse(pending.isDone());
                                        assertFalse(trigger.isDone());
                                        fixture.clock.advance(Duration.ZERO);
                                    } else if (origin == Origin.REQUEST) {
                                        assertTrue(request.set("stop"));
                                    } else {
                                        assertTrue(trigger.setException(failure));
                                        Checkpoints.checkpoint();
                                    }
                                    assertTrue(child.convergenceFuture().isDone());
                                    observed.add(child.finish());
                                    // Cancellation can turn an assertion in this member into a late failure.
                                    restored.add(GroupScheduleFixture.USER.get());
                                    return "parent";
                                }
                            })
                            .runAll();
                    String input = "origin=" + origin + " filter=" + choice;
                    assertEquals(List.of((choice == 0 ? "parent" : "-") + "/legacy"), facts, input);
                    assertEquals(1, observed.size(), input);
                    assertEquals(List.of("parent"), restored, input);
                    TaskGroupResult<Void> child = observed.get(0);
                    assertTrue(pending.isCancelled(), input);
                    assertEquals(
                            "ok",
                            child.resultOf(GroupScheduleFixture.FIRST)
                                    .termination()
                                    .value(),
                            input);
                    if (origin == Origin.CHILD_FAILURE) {
                        assertSame(failure, child.termination().failure(), input);
                        assertEquals("parent", outer.valuesOrThrow().valueOf(GroupScheduleFixture.FIRST), input);
                        assertEquals(
                                CancellationReason.Kind.ABORTED_BY_FAIL_FAST,
                                verifyNotNull(child.resultOf(GroupScheduleFixture.SOURCE)
                                                .cancellationReason())
                                        .kind(),
                                input);
                    } else {
                        CancellationReason.Kind reason = origin == Origin.CHECKPOINT
                                ? CancellationReason.Kind.DEADLINE_EXCEEDED
                                : CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE;
                        assertEquals(
                                reason,
                                verifyNotNull(child.termination().cancellationReason())
                                        .kind(),
                                input);
                        assertEquals(
                                reason,
                                verifyNotNull(child.resultOf(GroupScheduleFixture.SOURCE)
                                                .cancellationReason())
                                        .kind(),
                                input);
                        assertEquals(
                                reason,
                                verifyNotNull(child.resultOf(GroupScheduleFixture.SECOND)
                                                .cancellationReason())
                                        .kind(),
                                input);
                        assertEquals(
                                reason,
                                verifyNotNull(outer.resultOf(GroupScheduleFixture.FIRST)
                                                .cancellationReason())
                                        .kind(),
                                input);
                        assertEquals(
                                origin == Origin.REQUEST ? CancellationReason.Kind.CANCELLED_BY_CALLER : reason,
                                verifyNotNull(outer.termination().cancellationReason())
                                        .kind(),
                                input);
                    }
                    assertEquals(0, fixture.clock.pendingHandles());
                }
            } finally {
                ttl.remove();
            }
        }
    }

    private static final UnitSpec INHERIT = BatchOptions.inheritTimeout("child").spec();

    @Test
    void cancellationParentSuppliesTheClockWhileStructuralParentSuppliesTheDefaultCeiling() {
        var executor = MoreExecutors.newDirectExecutorService();
        var id = ParId.of("origin");
        try (var runtime = ParRuntime.builder().register(id, executor).build()) {
            var caller = runtime.par(id);
            var structural = MultiTaskContext.resolve(MultiTaskContext.resolution(INHERIT, 1)
                    .deadlineCeilingNanos(30)
                    .ticker(new ManualClock().ticker())
                    .executor(caller));
            for (long tokenLimit : new long[] {10, 30, 50}) {
                ManualClock clock = new ManualClock();
                CancellationToken parent = new CancellationToken(null, tokenLimit, clock.ticker(), clock.scheduler());
                for (boolean reversed : List.of(false, true)) {
                    for (Long cap : new Long[] {null, 8L, 40L, Long.MAX_VALUE}) {
                        var request = MultiTaskContext.resolution(INHERIT, 1).ticker(new ManualClock().ticker());
                        if (reversed) request.cancellationParent(parent).structuralParent(structural);
                        else request.structuralParent(structural).cancellationParent(parent);
                        if (cap != null) request.deadlineCeilingNanos(cap);
                        var child = MultiTaskContext.resolve(request);
                        long expected = cap == null ? 30 : cap;
                        assertThat(child.parentExecutor())
                                .isSameAs(caller.executorRuntime().identity());
                        assertThat(child.structuralParent()).isSameAs(structural);
                        assertThat(child.deadlineNanos()).isEqualTo(expected);
                        CancellationToken token = child.cancellationToken();
                        assertThat(token.cancellationParent()).isSameAs(parent);
                        assertThat(token.ticker()).isSameAs(clock.ticker());
                        assertThat(token.timeoutScheduler()).isSameAs(clock.scheduler());
                        assertThat(token.deadlineNanos())
                                .as("limit=%s cap=%s reversed=%s", tokenLimit, cap, reversed)
                                .isEqualTo(Math.min(tokenLimit, expected));
                    }
                }
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private static final ScopeLocal<Object> USER = ScopeLocal.named("user");
    private static final ScopeLocal<Object> ALIAS = ScopeLocal.named("user");
    private static final ScopeLocal<Object> TRACE = ScopeLocal.named("trace");
    private static final ScopeLocal<Object> ABSENT = ScopeLocal.named("user");
    private static final List<ScopeLocal<Object>> KEYS = List.of(USER, ALIAS, TRACE, ABSENT);
    private static final Object FALLBACK = new Object();
    private static final Duration LIMIT = Duration.ofSeconds(10);
    private static final ParId DIRECT = ParId.of("inline");

    private static void checkSnapshot(
            ScopeContext snapshot, String scenario, @org.jspecify.annotations.Nullable Object... expected) {
        for (int index = 0; index < KEYS.size(); index++) {
            ScopeLocal<Object> key = KEYS.get(index);
            String input = scenario + " key=" + index;
            Object value = expected[index];
            if (value == null) {
                assertSame(FALLBACK, snapshot.orElse(key, FALLBACK), input);
                assertThrows(NoSuchElementException.class, () -> snapshot.get(key), input);
                assertFalse(snapshot.contains(key), input);
            } else {
                assertTrue(snapshot.contains(key), input);
                assertSame(value, snapshot.get(key), input);
                assertSame(value, snapshot.orElse(key, FALLBACK), input);
            }
        }
    }

    private static ScopeLocal<?>[] selection(int mask) {
        java.util.List<ScopeLocal<?>> selected = new java.util.ArrayList<>();
        for (int index = 0; index < KEYS.size(); index++) {
            if ((mask & (1 << index)) != 0) {
                selected.add(KEYS.get(index));
                selected.add(KEYS.get(index));
            }
        }
        return selected.toArray(new ScopeLocal<?>[0]);
    }

    @Test
    void projectionAndRemovalCommuteAcrossIndependentBranches() throws Exception {
        Object original = new Object();
        Object shared = new Object();
        ScopeContext base =
                ScopeContext.empty().with(USER, original).with(ALIAS, shared).with(TRACE, shared);
        TaskExecutionContext task = PreparedStates.singleTaskContext("reader");
        TaskExecutionContext previous = TaskExecutionContext.install(task);
        try {
            task.callWithInputs(ResolvedBindings.of(base.with(ABSENT, original)), () -> {
                for (int first = 0; first < 16; first++) {
                    ScopeLocal<?>[] selected = selection(first);
                    ScopeContext branch = base.select(selected).with(USER, shared);
                    Arrays.fill(selected, ABSENT);
                    for (int second = 0; second < 16; second++) {
                        ScopeLocal<?>[] projected = selection(second);
                        int intersection = (first | 1) & second;
                        for (int removed = 0; removed < KEYS.size(); removed++) {
                            ScopeLocal<?> key = KEYS.get(removed);
                            int retained = intersection & ~(1 << removed);
                            String input = "first=" + first + " second=" + second + " removed=" + removed;
                            Object[] expected = {
                                (retained & 1) != 0 ? shared : null,
                                (retained & 2) != 0 ? shared : null,
                                (retained & 4) != 0 ? shared : null,
                                null
                            };
                            checkSnapshot(branch.select(projected).without(key), input, expected);
                            checkSnapshot(branch.without(key).select(projected), input, expected);
                        }
                    }
                    checkSnapshot(
                            branch,
                            "branch=" + first,
                            shared,
                            (first & 2) != 0 ? shared : null,
                            (first & 4) != 0 ? shared : null,
                            null);
                    checkSnapshot(base, "ancestor", original, shared, shared, null);
                    assertSame(original, ABSENT.get());
                }
                return null;
            });
        } finally {
            TaskExecutionContext.restore(previous);
        }
    }

    @Test
    void diagnosticNamesAndBoundTypesCannotSupplyMissingValues() throws Exception {
        List<String> spaces = List.of("", " \t", "\u2003", "\u00a0", "\u202f", "\u3000");
        for (String left : spaces) {
            for (String right : spaces) {
                String blank = left + right;
                assertThrows(IllegalArgumentException.class, () -> ScopeLocal.named(blank), blank);
                for (String stem : List.of("x", "重复")) {
                    String name = left + stem + right;
                    ScopeLocal<String> text = ScopeLocal.named(name);
                    ScopeLocal<Integer> absent = ScopeLocal.named(name);
                    TaskExecutionContext task = PreparedStates.singleTaskContext("read");
                    TaskExecutionContext previous = TaskExecutionContext.install(task);
                    try {
                        task.callWithInputs(
                                ResolvedBindings.of(ScopeContext.empty().with(text, name)), () -> {
                                    assertSame(name, text.get());
                                    assertTrue(absent.find().isEmpty());
                                    assertThrows(NoSuchElementException.class, absent::get);
                                    ScopeContext captured = ScopeContext.capture();
                                    assertFalse(captured.contains(absent));
                                    assertEquals(9, captured.orElse(absent, 9));
                                    assertThrows(NoSuchElementException.class, () -> captured.get(absent));
                                    return null;
                                });
                    } finally {
                        TaskExecutionContext.restore(previous);
                    }
                    assertTrue(text.find().isEmpty());
                    assertThrows(NoSuchElementException.class, text::get);
                }
            }
        }
    }

    enum Source {
        ALL,
        NONE,
        ONLY,
        EXCEPT,
        SNAPSHOT
    }

    @ParameterizedTest
    @EnumSource(Source.class)
    void theLastSourceAndLastExplicitValuesResolveIndependently(Source last) throws Exception {
        Object user = new Object();
        Object alias = new Object();
        Object trace = new Object();
        Object saved = new Object();
        Object local = new Object();
        ScopeContext parent =
                ScopeContext.empty().with(USER, user).with(ALIAS, alias).with(TRACE, trace);
        ScopeContext snapshot = ScopeContext.empty().with(USER, saved).with(ALIAS, saved);
        ResolvedBindings inputs = ResolvedBindings.of(parent);
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        try (ParRuntime runtime = ParRuntime.builder().register(DIRECT, direct).build()) {
            Par par = runtime.par(DIRECT);
            TaskKey<ScopeContext> read = TaskKey.named("read");
            for (Source first : Source.values()) {
                for (int mask : new int[] {0, 3, 12, 15}) {
                    GroupStart group = runtime.groupInheriting("child").binding(USER, saved);
                    BatchOptions batch = BatchOptions.inheritTimeout("batch").binding(USER, saved);
                    TaskOptions task = TaskOptions.inheritTimeout().binding(USER, saved);
                    String scenario = first + " -> " + last + " mask=" + mask;
                    for (Source source : List.of(first, last)) {
                        ScopeLocal<?>[] keys = selection(mask);
                        switch (source) {
                            case ALL:
                                assertSame(group, group.inheritAll());
                                batch = batch.inheritAll();
                                task = task.inheritAll();
                                break;
                            case NONE:
                                assertSame(group, group.inheritNone());
                                batch = batch.inheritNone();
                                task = task.inheritNone();
                                break;
                            case ONLY:
                                assertSame(group, group.inheritOnly(keys));
                                batch = batch.inheritOnly(keys);
                                task = task.inheritOnly(keys);
                                break;
                            case EXCEPT:
                                assertSame(group, group.inheritExcept(keys));
                                batch = batch.inheritExcept(keys);
                                task = task.inheritExcept(keys);
                                break;
                            case SNAPSHOT:
                                assertSame(group, group.baseContext(snapshot));
                                batch = batch.baseContext(snapshot);
                                task = task.baseContext(snapshot);
                                break;
                        }
                        Arrays.fill(keys, ABSENT);
                    }
                    BatchOptions oldBatch = batch;
                    TaskOptions oldTask = task;
                    batch = batch.binding(USER, local);
                    task = task.binding(USER, local);
                    assertSame(group, group.binding(USER, local));
                    int inherited =
                            last == Source.ALL ? 7 : last == Source.ONLY ? mask : last == Source.EXCEPT ? ~mask : 0;
                    Object expectedAlias = last == Source.SNAPSHOT ? saved : (inherited & 2) != 0 ? alias : null;
                    Object expectedTrace = (inherited & 4) != 0 ? trace : null;
                    GroupStep declaration = group.par(read, par, ScopeContext::capture);
                    ScopeContext actual = runtime.group("parent", LIMIT)
                            .baseContext(parent)
                            .par(
                                    read,
                                    par,
                                    () -> declaration.runAll().valuesOrThrow().valueOf(read))
                            .runAll()
                            .valuesOrThrow()
                            .valueOf(read);
                    checkSnapshot(verifyNotNull(actual), scenario, local, expectedAlias, expectedTrace, null);
                    checkSnapshot(
                            batch.resolveContext(inputs, BindingLifetime.DEFAULT)
                                    .snapshot(),
                            scenario,
                            local,
                            expectedAlias,
                            expectedTrace,
                            null);
                    checkSnapshot(
                            task.resolveContext(inputs, BindingLifetime.DEFAULT).snapshot(),
                            scenario,
                            local,
                            expectedAlias,
                            expectedTrace,
                            null);
                    checkSnapshot(
                            oldTask.resolveContext(inputs, BindingLifetime.DEFAULT)
                                    .snapshot(),
                            scenario,
                            saved,
                            expectedAlias,
                            expectedTrace,
                            null);
                    checkSnapshot(
                            oldBatch.resolveContext(inputs, BindingLifetime.DEFAULT)
                                    .snapshot(),
                            scenario,
                            saved,
                            expectedAlias,
                            expectedTrace,
                            null);
                }
            }
        } finally {
            direct.shutdownNow();
        }
    }

    private static final class Opaque {
        private int callbacks;

        @Override
        public int hashCode() {
            throw unexpected();
        }

        @Override
        public boolean equals(Object other) {
            throw unexpected();
        }

        @Override
        public String toString() {
            throw unexpected();
        }

        private AssertionError unexpected() {
            callbacks++;
            return new AssertionError("application input inspected");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"012", "021", "102", "120", "201", "210"})
    void onlyTheGrantOwnerCanRevokeALookupAndSavedSnapshotsStayDetached(String order) throws Exception {
        Opaque shared = new Opaque();
        Opaque old = new Opaque();
        TaskExecutionContext task = PreparedStates.singleTaskContext("descendant");
        TaskExecutionContext previous = TaskExecutionContext.install(task);
        try {
            for (Source middle : Source.values()) {
                BindingLifetime[] owners = {new BindingLifetime(), new BindingLifetime(), new BindingLifetime()};
                BindingSpec root = BindingSpec.INHERIT
                        .binding(USER, shared)
                        .binding(ALIAS, old)
                        .binding(TRACE, old);
                ResolvedBindings parent = root.resolveContext(ResolvedBindings.EMPTY, owners[0]);
                BindingSpec child = BindingSpec.INHERIT.binding(ALIAS, shared);
                int userOwner = 0;
                switch (middle) {
                    case NONE:
                        child = child.inheritNone();
                        userOwner = -1;
                        break;
                    case ONLY:
                        child = child.inheritOnly(USER);
                        break;
                    case EXCEPT:
                        child = child.inheritExcept(USER);
                        userOwner = -1;
                        break;
                    case SNAPSHOT:
                        child = child.baseContext(parent.snapshot());
                        userOwner = 1;
                        break;
                    case ALL:
                        child = child.binding(USER, shared);
                        userOwner = 1;
                        break;
                }
                ResolvedBindings selected = child.resolveContext(parent, owners[1]);
                TaskOptions leaf = TaskOptions.inheritTimeout().binding(TRACE, shared);
                ResolvedBindings descendant = leaf.resolveContext(selected, owners[2]);
                int[] grants = {userOwner, 1, 2, -1};
                boolean[] closed = new boolean[3];
                ScopeContext[] snapshots = new ScopeContext[4];
                Object[][] expected = new Object[4][4];
                for (int step = 0; step <= 3; step++) {
                    String input = "middle=" + middle + " close=" + order + " step=" + step;
                    if (step > 0) {
                        int owner = order.charAt(step - 1) - '0';
                        owners[owner].close();
                        closed[owner] = true;
                    }
                    Object[] live = expected[step];
                    snapshots[step] = task.callWithInputs(descendant, () -> {
                        for (int i = 0; i < KEYS.size(); i++) {
                            ScopeLocal<Object> key = KEYS.get(i);
                            String scenario = input + " key=" + i;
                            if (grants[i] < 0) {
                                assertThrows(NoSuchElementException.class, key::get, scenario);
                                assertTrue(key.find().isEmpty(), scenario);
                            } else if (closed[grants[i]]) {
                                assertThrows(IllegalStateException.class, key::get, scenario);
                                assertThrows(IllegalStateException.class, key::find, scenario);
                            } else {
                                live[i] = shared;
                                assertSame(shared, key.get(), scenario);
                                assertSame(shared, key.find().orElseThrow(), scenario);
                            }
                        }
                        return ScopeContext.capture();
                    });
                    checkSnapshot(snapshots[step], input, live);
                    BindingLifetime renewed = new BindingLifetime();
                    ResolvedBindings later = leaf.resolveContext(selected, renewed);
                    checkSnapshot(later.snapshot(), input, live[0], live[1], shared, null);
                    renewed.close();
                }
                for (int step = 0; step < snapshots.length; step++) {
                    ScopeContext saved = snapshots[step];
                    String input = "import " + middle + " " + order + " step=" + step;
                    BindingLifetime receiver = new BindingLifetime();
                    ResolvedBindings imported =
                            BindingSpec.INHERIT.baseContext(saved).resolveContext(parent, receiver);
                    checkSnapshot(task.callWithInputs(imported, ScopeContext::capture), input, expected[step]);
                    receiver.close();
                    checkSnapshot(task.callWithInputs(imported, ScopeContext::capture), input, null, null, null, null);
                    checkSnapshot(saved, input, expected[step]);
                }
            }
        } finally {
            TaskExecutionContext.restore(previous);
        }
        assertEquals(0, shared.callbacks);
        assertEquals(0, old.callbacks);
    }
}
