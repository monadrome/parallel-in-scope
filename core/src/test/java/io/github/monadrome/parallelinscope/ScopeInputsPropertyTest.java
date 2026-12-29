package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.junit.jupiter.api.Assertions.*;

import com.google.common.util.concurrent.MoreExecutors;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Tracks inputs by key position, independently of the maps and ownership in the resolver. */
class ScopeInputsPropertyTest {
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
