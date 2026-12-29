package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.junit.jupiter.api.Assertions.*;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Properties of {@code design/group-one-shot-api-refactor-codex.md}. */
class TypedGroupPropertyTest {
    private static final TaskKey<Object> C = TaskKey.named(" c ");

    private static GroupDraftFixture.Source pendingUntilObserved(Object value) {
        // Rejected calls must leave a pending source untouched. If a broken stage guard admits
        // the call, complete it at registration so the test can report the unexpected subscription
        // instead of waiting for its own thread to settle the source with the manual clock stopped.
        return new GroupDraftFixture.Source() {
            @Override
            public void addListener(Runnable action, Executor executor) {
                if (!isDone()) succeed(value);
                super.addListener(action, executor);
            }
        };
    }

    enum Admission {
        SUCCESS,
        CLOSED,
        NO_PARENT
    }

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @EnumSource(Admission.class)
    @SuppressWarnings("NullAway")
    void onlyTheCurrentStageCanTransferOwnershipEvenWhenAdmissionFails(Admission admission) throws Exception {
        try (GroupDraftFixture fixture = new GroupDraftFixture()) {
            ExecutorService other = Executors.newSingleThreadExecutor();
            GroupDraftFixture.Source first = pendingUntilObserved(GroupDraftFixture.A);
            GroupDraftFixture.Source last = pendingUntilObserved(C);
            AtomicInteger calls = new AtomicInteger();
            GroupStart start = admission == Admission.NO_PARENT
                    ? fixture.runtime.groupInheriting("draft")
                    : fixture.runtime.group("draft", GroupDraftFixture.LIMIT);
            try (ParRuntime foreign = ParRuntime.builder()
                    .register(GroupDraftFixture.POOL, fixture.inline)
                    .build()) {
                Par wrong = foreign.par(GroupDraftFixture.POOL);
                assertSame(start, start.closeGrace(Duration.ZERO));
                assertRejectedOffThread(other, () -> start.adopt(null, first), start::runAll);
                assertThrows(IllegalArgumentException.class, () -> start.adopt(GroupDraftFixture.A, wrong, first));
                GroupStep one = start.adopt(GroupDraftFixture.A, first);
                assertThrows(IllegalStateException.class, () -> start.par(null, null, null));
                assertThrows(IllegalStateException.class, start::runAll);
                assertRejectedOffThread(other, () -> one.par(null, null, null), one::runAll);
                assertThrows(IllegalArgumentException.class, () -> one.adopt(GroupDraftFixture.B, fixture.par, first));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> one.adopt(TaskKey.named(GroupDraftFixture.A.name()), last));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> one.combine(GroupDraftFixture.A, fixture.par, values -> null));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> one.par(GroupDraftFixture.B, wrong, calls::incrementAndGet));
                assertThrows(NullPointerException.class, () -> one.par(GroupDraftFixture.B, fixture.par, null));
                GroupStep two = one.par(GroupDraftFixture.B, fixture.par, calls::incrementAndGet);
                assertThrows(IllegalStateException.class, () -> one.adopt(null, last));
                assertThrows(IllegalStateException.class, one::runAll);
                assertThrows(IllegalArgumentException.class, () -> two.adopt(GroupDraftFixture.B, fixture.par, last));
                GroupStep three = two.adopt(C, fixture.par, last);
                assertThrows(
                        IllegalArgumentException.class,
                        () -> three.combineValues(GroupDraftFixture.END, wrong, values -> null));
                CombinedGroupStep<Object> combined =
                        three.combine(GroupDraftFixture.END, fixture.par, values -> calls.incrementAndGet());
                assertRejectedOffThread(other, combined::runAll);
                for (Executable stale : List.<Executable>of(start::runAll, one::runAll, two::runAll, three::runAll)) {
                    assertThrows(IllegalStateException.class, stale);
                }
                assertEquals(0, calls.get());
                for (GroupDraftFixture.Source source : List.of(first, last)) {
                    assertEquals(0, source.listeners);
                    assertTrue(source.cancellations.isEmpty());
                    assertFalse(source.isDone());
                }
                if (admission == Admission.SUCCESS) {
                    first.succeed(GroupDraftFixture.A);
                    last.succeed(C);
                    TaskGroupResult<Object> result = combined.runAll().orThrow();
                    assertEquals(
                            List.of(GroupDraftFixture.A.name(), GroupDraftFixture.B.name(), C.name()),
                            result.results().keySet().asList());
                    assertSame(GroupDraftFixture.A, result.valuesOrThrow().valueOf(GroupDraftFixture.A));
                    assertEquals(1, result.valuesOrThrow().valueOf(GroupDraftFixture.B));
                    assertSame(C, result.valuesOrThrow().valueOf(C));
                    assertEquals(2, result.terminalValueOrThrow());
                } else if (admission == Admission.CLOSED) {
                    fixture.runtime.close();
                    assertThrows(IllegalStateException.class, combined::runAll);
                } else {
                    assertThrows(IllegalArgumentException.class, combined::runAll);
                }
                // A closed runtime and a stale stage throw the same exception. Only the first enters admission.
                ScopeLifecycleMetrics.Counts counts =
                        fixture.runtime.scopeLifecycleMetrics().scope(ParRuntimeStats.Kind.GROUP);
                assertEquals(1, counts.started(), admission.name());
                assertThrows(IllegalStateException.class, combined::runAll);
                assertEquals(1, counts.started(), admission.name());
                assertEquals(admission == Admission.SUCCESS ? 2 : 0, calls.get());
                for (GroupDraftFixture.Source source : List.of(first, last)) {
                    assertEquals(admission == Admission.SUCCESS ? 1 : 0, source.listeners);
                    assertEquals(admission == Admission.SUCCESS ? List.of() : List.of(true), source.cancellations);
                }
            } finally {
                other.shutdownNow();
            }
        }
    }

    private static void assertRejectedOffThread(ExecutorService other, Executable... rejected) throws Exception {
        other.submit(() -> {
                    for (Executable action : rejected) {
                        assertThrows(IllegalStateException.class, action);
                    }
                })
                .get(2, TimeUnit.SECONDS);
    }

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @Test
    @SuppressWarnings("NullAway")
    void namesRetainSpacesAndOnlyTheOriginalKeyCanAddressItsValue() {
        try (GroupDraftFixture fixture = new GroupDraftFixture()) {
            assertThrows(NullPointerException.class, () -> TaskKey.named(null));
            List<String> spaces = List.of("", " ", "\t\n", " \r\n ");
            for (String left : spaces) {
                for (String right : spaces) {
                    assertThrows(IllegalArgumentException.class, () -> TaskKey.named(left + right));
                    for (String stem : List.of("Aa", "BB", "customer", "顾客")) {
                        String name = left + stem + right;
                        TaskKey<String> key = TaskKey.named(name);
                        TaskKey<Integer> fresh = TaskKey.named(name);
                        assertEquals(name, key.name());
                        assertEquals(name, key.toString());
                        assertNotEquals(key, fresh);
                        TaskGroupResult<Void> result = fixture.runtime
                                .group("names", GroupDraftFixture.LIMIT)
                                .par(key, fixture.par, () -> name)
                                .runAll();
                        assertSame(name, result.valuesOrThrow().valueOf(key));
                        assertThrows(IllegalArgumentException.class, () -> result.resultOf(fresh));
                        assertThrows(
                                IllegalArgumentException.class,
                                () -> result.valuesOrThrow().valueOf(fresh));
                    }
                }
            }
        }
    }

    private static final ParId POOL = ParId.of("captured");
    private static final Duration LIMIT = Duration.ofSeconds(10);
    private static final TaskKey<GroupValues> END = TaskKey.named("terminal");
    private static final String PRIVATE = "private-member-";
    private final ManualClock clock = new ManualClock();
    private final List<Runnable> commands = new ArrayList<>();
    private final ExecutorService direct = MoreExecutors.newDirectExecutorService();
    private final ExecutorService captured = new ForwardingExecutorService() {
        @Override
        protected ExecutorService delegate() {
            return direct;
        }

        @Override
        public void execute(Runnable command) {
            commands.add(command);
        }
    };
    private final ParRuntime runtime = ParRuntime.builder()
            .ticker(clock.ticker())
            .timeoutScheduler(clock.scheduler())
            .register(POOL, captured)
            .build();
    private final Par par = runtime.par(POOL);

    @AfterEach
    void shutDown() {
        runtime.close();
        direct.shutdownNow();
    }

    private static final class Value {
        private int revision;
        private int renders;

        @Override
        public String toString() {
            renders++;
            throw new AssertionError("rendered private value");
        }
    }

    private static final class Copies extends TransmittableThreadLocal<List<Integer>> {
        private int count;
        private final Set<Integer> seen = new HashSet<>();

        @Override
        public List<Integer> copy(List<Integer> original) {
            List<Integer> copy = new ArrayList<>(original);
            copy.add(++count);
            return copy;
        }

        void useCopy() {
            List<Integer> local = get();
            assertEquals(2, local.size());
            assertEquals(42, local.get(0));
            assertTrue(seen.add(local.get(1)));
            local.clear();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 3, 31, 32, 33, 65})
    void replacingMembersWithAdoptedValuesChangesOnlyHandoffsAndCopies(int size) throws Exception {
        Value shared = new Value();
        List<Object> expected = new ArrayList<>();
        List<TaskKey<Object>> keys = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            // Equal String hashes must still select different positions.
            keys.add(TaskKey.named(PRIVATE + (i == 0 ? "Aa" : i == 1 ? "BB" : Integer.toString(i))));
            expected.add(i % 5 == 1 ? null : i % 5 == 2 ? "value-" + i : i % 5 == 3 ? new Object() : shared);
        }
        for (int stride : new int[] {0, 2, 1}) {
            for (boolean reversed : new boolean[] {true, false}) {
                String scenario = "size=" + size + " adoptStride=" + stride + " reversed=" + reversed;
                // Keep the copier counters private to this schedule. The binding is removed below.
                @SuppressWarnings("ThreadLocalUsage")
                Copies copies = new Copies();
                try {
                    copies.set(new ArrayList<>(List.of(17)));
                    checkValues(keys, expected, copies, stride, reversed, shared, scenario);
                } finally {
                    copies.remove();
                }
            }
        }
        assertEquals(0, shared.renders);
    }

    private void checkValues(
            List<TaskKey<Object>> keys,
            List<Object> expected,
            Copies copies,
            int stride,
            boolean reversed,
            Value shared,
            String scenario)
            throws Exception {
        GroupDraft.Start start = runtime.groupDraft("values", LIMIT);
        GroupDraft.Step draft = null;
        List<Runnable> settle = new ArrayList<>();
        int ordinary = 0;
        for (int index = 0; index < keys.size(); index++) {
            TaskKey<Object> key = keys.get(index);
            Object value = expected.get(index);
            if (stride > 0 && index % stride == 0) {
                SettableFuture<Object> source = SettableFuture.create();
                draft = draft == null ? start.adopt(key, source) : draft.adopt(key, source);
                settle.add(() -> assertTrue(source.set(value), scenario));
            } else {
                int command = ordinary++;
                java.util.concurrent.Callable<Object> body = () -> {
                    copies.useCopy();
                    return value;
                };
                draft = draft == null ? start.par(key, par, body) : draft.par(key, par, body);
                settle.add(() -> commands.get(command).run());
            }
        }
        GroupDraft.Combined<GroupValues> combined = draft == null
                ? null
                : draft.combineValues(END, par, values -> {
                    copies.useCopy();
                    return values;
                });
        assertEquals(0, copies.count, scenario);
        assertTrue(commands.isEmpty(), scenario);
        assertEquals(0, clock.pendingHandles(), scenario);
        copies.set(new ArrayList<>(List.of(42)));
        try (TaskGroup<?> group = combined == null ? start.submitAll() : combined.submitAll()) {
            int delivered = ordinary + (combined == null ? 0 : 1);
            assertEquals(ordinary, commands.size(), scenario);
            assertEquals(delivered, copies.count, scenario);
            assertEquals(List.of(42), copies.get(), scenario);
            copies.set(new ArrayList<>(List.of(99)));
            if (reversed) {
                Collections.reverse(settle);
            }
            for (Runnable release : settle) {
                assertFalse(group.awaitExecutionExit(Duration.ZERO), scenario);
                assertEquals(ordinary, commands.size(), scenario);
                assertFalse(group.convergenceFuture().isDone(), scenario);
                release.run();
                assertEquals(List.of(99), copies.get(), scenario);
            }
            assertEquals(delivered, commands.size(), scenario);
            if (combined != null) {
                assertFalse(group.convergenceFuture().isDone(), scenario);
                assertFalse(group.terminalFuture().orElseThrow().isDone(), scenario);
                assertFalse(group.awaitExecutionExit(Duration.ZERO), scenario);
                commands.get(ordinary).run();
            }
            assertEquals(delivered, copies.count, scenario);
            assertEquals(delivered, copies.seen.size(), scenario);
            assertEquals(List.of(99), copies.get(), scenario);
            assertTrue(group.convergenceFuture().isDone(), scenario);
            assertTrue(group.awaitExecutionExit(Duration.ZERO), scenario);
            TaskGroupResult<?> result = group.finish().orThrow();
            assertTrue(group.awaitExecutionExit(Duration.ZERO), scenario);
            assertTrue(result.executionExitConfirmed(), scenario);
            assertEquals(keys.size(), result.results().size(), scenario);
            assertEquals(keys.size(), result.members().size(), scenario);
            shared.revision++;
            checkView(result.valuesOrThrow(), keys, expected, scenario);
            if (combined == null) {
                assertNull(result.terminalResult(), scenario);
            } else {
                assertSame(result.terminalResult(), result.resultOf(END), scenario);
                checkView(verifyNotNull(result.resultOf(END).valueOrThrow()), keys, expected, scenario);
                Value reread = (Value) verifyNotNull(result.valuesOrThrow().valueAt(0));
                assertEquals(shared.revision, reread.revision, scenario);
            }
            checkInvalidLookups(group, result, keys.size(), scenario);
            for (int i = 0; i < keys.size(); i++) {
                TaskKey<Object> key = keys.get(i);
                String input = scenario + " index=" + i;
                assertSame(group.futureAt(i), group.futureOf(key), input);
                assertSame(group.futureOf(key), group.futureOf(key.name()), input);
                assertEquals(key.name(), result.results().keySet().asList().get(i), input);
                assertSame(result.resultAt(i), result.resultOf(key), input);
                assertSame(result.resultAt(i), result.resultOf(key.name()), input);
                assertSame(expected.get(i), result.resultAt(i).valueOrThrow(), input);
                assertSame(
                        expected.get(i),
                        verifyNotNull(result.members().get(key.name())).result(),
                        input);
            }
        } finally {
            commands.clear();
        }
    }

    @SuppressWarnings("NullAway")
    private static void checkView(
            GroupValues view, List<TaskKey<Object>> keys, List<Object> expected, String scenario) {
        assertEquals(keys.size(), view.size(), scenario);
        assertFalse(view.toString().contains(PRIVATE), scenario);
        for (int index = 0; index < keys.size(); index++) {
            TaskKey<Object> key = keys.get(index);
            String input = scenario + " index=" + index;
            assertSame(expected.get(index), view.valueAt(index), input);
            assertSame(expected.get(index), view.valueOf(key), input);
            assertSame(expected.get(index), view.valueOf(key.name()), input);
            assertThrows(IllegalArgumentException.class, () -> view.valueOf(TaskKey.named(key.name())), input);
        }
        assertThrows(IllegalArgumentException.class, () -> view.valueOf(END), scenario);
        assertThrows(IllegalArgumentException.class, () -> view.valueOf(END.name()), scenario);
        assertThrows(NullPointerException.class, () -> view.valueOf((TaskKey<?>) null), scenario);
        assertThrows(NullPointerException.class, () -> view.valueOf((String) null), scenario);
        assertThrows(IndexOutOfBoundsException.class, () -> view.valueAt(-1), scenario);
        assertThrows(IndexOutOfBoundsException.class, () -> view.valueAt(keys.size()), scenario);
    }

    @SuppressWarnings("NullAway")
    private static void checkInvalidLookups(TaskGroup<?> group, TaskGroupResult<?> result, int size, String scenario) {
        assertThrows(IllegalArgumentException.class, () -> group.futureOf(END), scenario);
        assertThrows(IllegalArgumentException.class, () -> group.futureOf(END.name()), scenario);
        assertThrows(IllegalArgumentException.class, () -> result.resultOf(END.name()), scenario);
        assertThrows(IllegalArgumentException.class, () -> result.resultOf(TaskKey.named(END.name())), scenario);
        assertThrows(NullPointerException.class, () -> result.resultOf((TaskKey<?>) null), scenario);
        assertThrows(NullPointerException.class, () -> result.resultOf((String) null), scenario);
        for (int index : new int[] {-1, size}) {
            assertThrows(IndexOutOfBoundsException.class, () -> group.futureAt(index), scenario);
            assertThrows(IndexOutOfBoundsException.class, () -> result.resultAt(index), scenario);
        }
    }

    private enum Role {
        MEMBER,
        SUCCESSFUL_TERMINAL,
        FAILED_TERMINAL
    }

    @Test
    void reusingKeysAcrossRunsCannotRedirectAReadOfEarlierSlots() throws Exception {
        TaskKey<String> first = TaskKey.named("Aa");
        TaskKey<String> second = TaskKey.named("BB");
        TaskKey<String> later = TaskKey.named("later");
        List<Runnable> reads = new ArrayList<>();
        Set<TaskId.GroupRun> identities = new HashSet<>();
        for (Role role : Role.values()) {
            for (boolean extra : new boolean[] {false, true}) {
                for (boolean swap : new boolean[] {false, true}) {
                    TaskKey<String> member = swap ? second : first;
                    TaskKey<String> other = swap ? first : second;
                    String value = "role=" + role + " extra=" + extra + " swap=" + swap;
                    IllegalStateException failure = new IllegalStateException(value);
                    GroupDraft.Step step = runtime.groupDraft("same", LIMIT).par(member, par, () -> value);
                    if (extra) {
                        step = step.par(later, par, () -> value + "-later");
                    }
                    try (TaskGroup<?> group = role == Role.MEMBER
                            ? step.par(other, par, () -> value + "-other").submitAll()
                            : step.combine(other, par, values -> {
                                        if (role == Role.FAILED_TERMINAL) {
                                            throw failure;
                                        }
                                        return value + "-other";
                                    })
                                    .submitAll()) {
                        for (int j = 0; j < commands.size(); j++) {
                            commands.get(j).run();
                        }
                        assertTrue(group.convergenceFuture().isDone(), value);
                        TaskGroupResult<?> result = group.finish();
                        assertTrue(identities.add(result.groupId()), value);
                        reads.add(() -> {
                            assertEquals(
                                    value, result.resultOf(member).termination().value(), value);
                            assertSame(result.resultAt(0), result.resultOf(member), value);
                            if (role == Role.FAILED_TERMINAL) {
                                assertSame(failure, result.resultOf(other).throwable(), value);
                                assertSame(
                                        result.resultOf(other),
                                        result.failedTaskResult().orElseThrow(),
                                        value);
                            } else {
                                assertEquals(
                                        value + "-other",
                                        result.resultOf(other).termination().value(),
                                        value);
                            }
                            if (extra) {
                                assertSame(result.resultAt(1), result.resultOf(later), value);
                                assertEquals(
                                        value + "-later",
                                        result.resultOf(later).termination().value(),
                                        value);
                            } else {
                                assertThrows(IllegalArgumentException.class, () -> result.resultOf(later), value);
                            }
                            if (role == Role.MEMBER) {
                                assertSame(result.resultAt(extra ? 2 : 1), result.resultOf(other), value);
                                assertNull(result.terminalResult(), value);
                            } else {
                                assertSame(result.terminalResult(), result.resultOf(other), value);
                            }
                        });
                    } finally {
                        commands.clear();
                    }
                }
            }
        }
        ExecutorService reader = Executors.newSingleThreadExecutor();
        try {
            reader.submit(() -> reads.forEach(Runnable::run)).get(3, TimeUnit.SECONDS);
        } finally {
            reader.shutdownNow();
        }
    }
}
