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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A saved declaration table supplies the oracle for every keyed, named and positional read. */
class GroupValuesPropertyTest {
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

    @Test
    void reusingKeysAcrossRunsCannotRedirectAReadOfEarlierSlots() throws Exception {
        TaskKey<String> first = TaskKey.named("Aa");
        TaskKey<String> second = TaskKey.named("BB");
        TaskKey<String> later = TaskKey.named("later");
        List<TaskGroupResult<?>> runs = new ArrayList<>();
        Set<TaskId.GroupRun> identities = new HashSet<>();
        for (int i = 0; i < 4; i++) {
            String value = "run-" + i;
            TaskKey<String> member = i % 2 == 0 ? first : second;
            TaskKey<String> other = i % 2 == 0 ? second : first;
            GroupDraft.Step step = runtime.groupDraft("same", LIMIT).par(member, par, () -> value);
            if (i == 3) {
                step = step.par(later, par, () -> value);
            }
            boolean fail = i == 2;
            try (TaskGroup<?> group = i < 2
                    ? step.par(other, par, () -> value + "-other").submitAll()
                    : step.combine(other, par, values -> {
                                if (fail) {
                                    throw new IllegalStateException(value);
                                }
                                return value + "-other";
                            })
                            .submitAll()) {
                for (int j = 0; j < commands.size(); j++) {
                    commands.get(j).run();
                }
                assertTrue(group.convergenceFuture().isDone());
                TaskGroupResult<?> result = group.finish();
                runs.add(result);
                assertTrue(identities.add(result.groupId()));
            } finally {
                commands.clear();
            }
        }
        ExecutorService reader = Executors.newSingleThreadExecutor();
        try {
            reader.submit(() -> {
                        for (int i = 0; i < runs.size(); i++) {
                            TaskGroupResult<?> result = runs.get(i);
                            TaskKey<String> member = i % 2 == 0 ? first : second;
                            TaskKey<String> other = i % 2 == 0 ? second : first;
                            assertEquals(
                                    "run-" + i,
                                    result.resultOf(member).termination().value());
                            assertSame(result.resultAt(0), result.resultOf(member));
                            if (i == 2) {
                                assertSame(
                                        result.resultOf(other),
                                        result.failedTaskResult().orElseThrow());
                            } else {
                                assertEquals(
                                        "run-" + i + "-other",
                                        result.resultOf(other).termination().value());
                            }
                            if (i < 3) {
                                assertThrows(IllegalArgumentException.class, () -> result.resultOf(later));
                            }
                            if (i >= 2) {
                                assertSame(result.terminalResult(), result.resultOf(other));
                            }
                        }
                    })
                    .get(3, TimeUnit.SECONDS);
        } finally {
            reader.shutdownNow();
        }
    }
}
