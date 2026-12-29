package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.BatchDeclarationFixture.Input;
import io.github.monadrome.parallelinscope.BatchDeclarationFixture.Terminal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Properties of {@code design/task-group-api-and-options.md}. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class GroupAndBatchOptionsDeclarationPropertyTest {
    private static final class Signal extends SimpleForwardingListenableFuture<Void> {
        int registrations;

        Signal() {
            super(SettableFuture.create());
        }

        @Override
        public void addListener(Runnable listener, Executor executor) {
            registrations++;
            super.addListener(listener, executor);
        }
    }

    @ParameterizedTest
    @EnumSource(Terminal.class)
    @SuppressWarnings("NullAway")
    void invalidTransitionsPreserveOnlyTheCurrentOwnerStage(Terminal terminal) throws Exception {
        try (BatchDeclarationFixture fixture = new BatchDeclarationFixture()) {
            ExecutorService stranger = Executors.newSingleThreadExecutor();
            try (ParRuntime other = ParRuntime.builder()
                    .register(BatchDeclarationFixture.ID, fixture.worker)
                    .build()) {
                for (List<Integer> values :
                        Arrays.asList(null, Collections.<Integer>emptyList(), BatchDeclarationFixture.INPUT)) {
                    String input = "values=" + values;
                    BatchStart start = fixture.par.batch("copy", BatchDeclarationFixture.LIMIT);
                    BatchStart alias = start.parallelism(1);
                    assertSame(start, alias, input);
                    stranger.submit(() -> assertThrows(IllegalStateException.class, () -> alias.parallelism(0)))
                            .get(5, TimeUnit.SECONDS);
                    assertThrows(NullPointerException.class, () -> start.map(values, null), input);
                    MappedBatch<Integer> mapped = alias.map(values, i -> i);
                    assertThrows(IllegalStateException.class, () -> start.map(values, null), input);
                    assertThrows(IllegalStateException.class, () -> alias.parallelism(0), input);
                    stranger.submit(() -> assertThrows(IllegalStateException.class, () -> mapped.raceK(0)))
                            .get(5, TimeUnit.SECONDS);
                    assertThrows(IllegalArgumentException.class, () -> mapped.raceK(0), input);
                    assertThrows(NullPointerException.class, () -> mapped.combine(null, replies -> replies), input);
                    assertThrows(NullPointerException.class, () -> mapped.combine(fixture.par, null), input);
                    assertThrows(
                            IllegalArgumentException.class,
                            () -> mapped.combine(other.par(BatchDeclarationFixture.ID), replies -> replies),
                            input);
                    Supplier<List<Integer>> run = terminal.declare(fixture.par, mapped, 3);
                    if (terminal == Terminal.COMBINE) {
                        assertThrows(IllegalStateException.class, () -> mapped.combine(fixture.par, null), input);
                    }
                    stranger.submit(() -> assertThrows(IllegalStateException.class, run::get))
                            .get(5, TimeUnit.SECONDS);
                    if (values == null || values.isEmpty()) {
                        if (terminal == Terminal.ALL) {
                            assertTrue(run.get().isEmpty(), input);
                        } else {
                            assertThrows(IllegalArgumentException.class, run::get, input);
                        }
                    } else {
                        assertEquals(values, run.get(), input);
                    }
                    assertThrows(IllegalStateException.class, run::get, input);
                    assertThrows(IllegalStateException.class, () -> mapped.raceK(0), input);
                }
            } finally {
                stranger.shutdownNow();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Terminal.class)
    void theFirstInputReadAlreadySeesAConsumedDraft(Terminal terminal) {
        try (BatchDeclarationFixture fixture = new BatchDeclarationFixture()) {
            for (Exception failure : Arrays.asList(null, new IllegalStateException(), new Exception())) {
                fixture.handoffs = 0;
                Signal source = new Signal();
                Input input = new Input(3, BatchDeclarationFixture.INPUT);
                Supplier<List<Integer>> run = terminal.declare(
                        fixture.par,
                        fixture.par
                                .batch("copy", BatchDeclarationFixture.LIMIT)
                                .cancelOn(source)
                                .map(input, i -> i),
                        3);
                assertEquals(0, input.reads);
                assertEquals(0, source.registrations);
                assertEquals(0, fixture.handoffs);
                input.onRead = () -> assertThrows(IllegalStateException.class, run::get);
                if (failure == null) {
                    assertEquals(BatchDeclarationFixture.INPUT, run.get());
                    assertEquals(1, source.registrations);
                    assertEquals(terminal == Terminal.COMBINE ? 4 : 3, fixture.handoffs);
                } else {
                    input.onCopy = () -> PreparedStates.throwUnchecked(failure);
                    assertSame(failure, assertThrows(failure.getClass(), run::get));
                    assertEquals(0, source.registrations);
                    assertEquals(0, fixture.handoffs);
                }
                assertTrue(input.reads > 0);
                assertThrows(IllegalStateException.class, run::get);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Terminal.class)
    void admissionAndCopyFailuresConsumeWithoutRegisteringOrRunning(Terminal terminal) {
        try (BatchDeclarationFixture fixture = new BatchDeclarationFixture()) {
            for (int index = 0; index < BatchDeclarationFixture.INPUT.size(); index++) {
                List<Integer> values = new ArrayList<>(BatchDeclarationFixture.INPUT);
                values.set(index, null);
                Signal source = new Signal();
                Supplier<List<Integer>> run = terminal.declare(
                        fixture.par,
                        fixture.par
                                .batch("null", BatchDeclarationFixture.LIMIT)
                                .cancelOn(source)
                                .map(values, i -> i),
                        1);
                assertThrows(NullPointerException.class, run::get, "index=" + index);
                assertThrows(IllegalStateException.class, run::get);
                assertEquals(0, source.registrations);
            }
            for (List<Integer> values :
                    Arrays.asList(BatchDeclarationFixture.INPUT, Collections.<Integer>emptyList(), null)) {
                Supplier<List<Integer>> missing = terminal.declare(
                        fixture.par, fixture.par.batchInheriting("child").map(values, i -> i), 1);
                assertThrows(IllegalArgumentException.class, missing::get);
                assertThrows(IllegalStateException.class, missing::get);
                Signal source = new Signal();
                Supplier<List<Integer>> empty = terminal.declare(
                        fixture.par,
                        fixture.par
                                .batch("empty", BatchDeclarationFixture.LIMIT)
                                .cancelOn(source)
                                .map(
                                        BatchDeclarationFixture.INPUT.equals(values)
                                                ? new Input(1, Collections.emptyList())
                                                : values,
                                        i -> i),
                        1);
                if (terminal == Terminal.ALL) {
                    assertTrue(empty.get().isEmpty());
                } else {
                    assertThrows(IllegalArgumentException.class, empty::get);
                }
                assertEquals(0, source.registrations);
            }
            Input unread = new Input(3, BatchDeclarationFixture.INPUT);
            try (ParRuntime measured = ParRuntime.builder()
                    .register(BatchDeclarationFixture.ID, fixture.worker)
                    .recordScopeLifecycleMetrics()
                    .build()) {
                Par entry = measured.par(BatchDeclarationFixture.ID);
                MappedBatch<Integer> mapped =
                        entry.batch("closed", BatchDeclarationFixture.LIMIT).map(unread, i -> i);
                Supplier<List<Integer>> closed = terminal.declare(entry, mapped, 1);
                ScopeLifecycleMetrics.Counts counts =
                        measured.scopeLifecycleMetrics().scope(terminal.kind);
                measured.close();
                // Refusal and stale reuse throw the same exception. Only refusal reaches admission.
                assertThrows(IllegalStateException.class, closed::get);
                assertEquals(1, counts.undelivered(ScopeLifecycleMetrics.Stage.ADMISSION));
                assertThrows(IllegalStateException.class, closed::get);
                assertThrows(IllegalStateException.class, () -> mapped.raceK(0));
                assertEquals(1, counts.started());
                assertEquals(1, counts.undelivered(ScopeLifecycleMetrics.Stage.ADMISSION));
            }
            assertEquals(0, unread.reads);
            assertEquals(0, fixture.handoffs);
        }
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void onlyValidationRequiringACopyConsumesTheRaceChoice(JoinPolicy policy) {
        try (BatchDeclarationFixture fixture = new BatchDeclarationFixture()) {
            for (int estimate : new int[] {0, 1, 3, 7}) {
                for (int k : new int[] {Integer.MIN_VALUE, 0, 1, 3, 4, Integer.MAX_VALUE}) {
                    String description = "estimate=" + estimate + ", k=" + k;
                    Signal source = new Signal();
                    Input input = new Input(estimate, BatchDeclarationFixture.INPUT);
                    fixture.handoffs = 0;
                    MappedBatch<Integer> mapped = fixture.par
                            .batch("race", BatchDeclarationFixture.LIMIT)
                            .cancelOn(source)
                            .parallelism(2)
                            .joinPolicy(policy)
                            .map(input, i -> i);
                    if (k < 1 || policy == JoinPolicy.AWAIT_ALL) {
                        assertThrows(IllegalArgumentException.class, () -> mapped.raceK(k), description);
                        assertEquals(0, input.reads, description);
                        assertEquals(0, source.registrations, description);
                        assertEquals(
                                BatchDeclarationFixture.INPUT, mapped.runAll().valuesOrThrow(), description);
                    } else if (k > BatchDeclarationFixture.INPUT.size()) {
                        assertThrows(IllegalArgumentException.class, () -> mapped.raceK(k), description);
                        assertTrue(input.reads > 0, description);
                        assertEquals(0, source.registrations, description);
                        assertEquals(0, fixture.handoffs, description);
                    } else {
                        BatchRaceResult<Integer> result = mapped.raceK(k);
                        assertEquals(
                                BatchDeclarationFixture.INPUT.subList(0, k), result.winnerValuesOrThrow(), description);
                        assertEquals(
                                BatchDeclarationFixture.INPUT.size(),
                                result.results().size(),
                                description);
                        assertEquals(1, source.registrations, description);
                    }
                    assertThrows(IllegalStateException.class, mapped::runAll, description);
                }
            }
        }
    }

    @Test
    @SuppressWarnings("NullAway")
    void shortcutsAndOptionsHaveTheSameDefaultsAndValidation() {
        try (BatchDeclarationFixture fixture = new BatchDeclarationFixture()) {
            assertThrows(NullPointerException.class, () -> fixture.par.batch(null));
            for (Duration invalid :
                    Arrays.asList(null, Duration.ZERO, Duration.ofNanos(-1), Duration.ofSeconds(Long.MIN_VALUE))) {
                Class<? extends RuntimeException> error =
                        invalid == null ? NullPointerException.class : IllegalArgumentException.class;
                assertThrows(error, () -> fixture.par.batch("name", invalid));
                assertThrows(error, () -> BatchOptions.timeout("name", invalid));
            }
            for (String name : Arrays.asList(null, "", "   ", "\t\n")) {
                Class<? extends RuntimeException> error =
                        name == null ? NullPointerException.class : IllegalArgumentException.class;
                assertThrows(error, () -> fixture.par.batch(name, BatchDeclarationFixture.LIMIT));
                assertThrows(error, () -> fixture.par.batchInheriting(name));
                assertThrows(error, () -> BatchOptions.timeout(name, BatchDeclarationFixture.LIMIT));
                assertThrows(error, () -> BatchOptions.inheritTimeout(name));
            }
            String name = "  read  ";
            Duration saturated = Duration.ofSeconds(Long.MAX_VALUE);
            BatchOptions options = BatchOptions.timeout(name, saturated);
            assertNotSame(fixture.par.batch(options), fixture.par.batch(options));
            fixture.clock.advance(Duration.ofSeconds(1));
            for (BatchStart start : ImmutableList.of(fixture.par.batch(name, saturated), fixture.par.batch(options))) {
                checkSettings(
                        start,
                        name,
                        BatchDeclarationFixture.INPUT.size(),
                        JoinPolicy.FAIL_FAST,
                        "none",
                        Long.MAX_VALUE - 1);
            }
            long parentDeadline = fixture.clock.read() + BatchDeclarationFixture.LIMIT.toNanos();
            fixture.par
                    .batch("root", BatchDeclarationFixture.LIMIT)
                    .map(Collections.singleton(1), ignored -> {
                        fixture.clock.advance(Duration.ofSeconds(2));
                        Duration remaining = Duration.ofNanos(parentDeadline - fixture.clock.read());
                        for (Duration timeout : ImmutableList.of(
                                Duration.ofNanos(1),
                                Duration.ofSeconds(3),
                                remaining,
                                BatchDeclarationFixture.LIMIT,
                                saturated)) {
                            Duration effective = timeout.compareTo(remaining) < 0 ? timeout : remaining;
                            long deadline = fixture.clock.read() + effective.toNanos();
                            for (BatchStart start : ImmutableList.of(
                                    fixture.par.batch(name, timeout),
                                    fixture.par.batch(BatchOptions.timeout(name, timeout)))) {
                                checkSettings(
                                        start,
                                        name,
                                        BatchDeclarationFixture.INPUT.size(),
                                        JoinPolicy.FAIL_FAST,
                                        "none",
                                        deadline);
                            }
                        }
                        for (BatchStart start : ImmutableList.of(
                                fixture.par.batchInheriting(name),
                                fixture.par.batch(BatchOptions.inheritTimeout(name)))) {
                            checkSettings(
                                    start,
                                    name,
                                    BatchDeclarationFixture.INPUT.size(),
                                    JoinPolicy.FAIL_FAST,
                                    "none",
                                    parentDeadline);
                        }
                        return 1;
                    })
                    .runAll()
                    .orThrow();
        }
    }

    private static final ScopeLocal<String> KEY = ScopeLocal.named("key");

    @Test
    @SuppressWarnings("NullAway")
    void successfulWritesBelongOnlyToTheirDraftAndInvalidWritesLeaveThemIntact() {
        try (BatchDeclarationFixture fixture = new BatchDeclarationFixture()) {
            BatchOptions original = BatchOptions.timeout("scope", BatchDeclarationFixture.LIMIT)
                    .parallelism(1)
                    .binding(KEY, "original");
            for (int width : new int[] {1, 2, Integer.MAX_VALUE}) {
                for (JoinPolicy policy : JoinPolicy.values()) {
                    BatchStart changed = fixture.par.batch(original);
                    BatchStart untouched = fixture.par.batch(original);
                    assertSame(
                            changed,
                            changed.parallelism(2)
                                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                                    .binding(KEY, "before"));
                    assertSame(
                            changed,
                            changed.parallelism(width).joinPolicy(policy).binding(KEY, "after"));
                    assertThrows(IllegalArgumentException.class, () -> changed.parallelism(-1));
                    assertThrows(NullPointerException.class, () -> changed.joinPolicy(null));
                    assertThrows(NullPointerException.class, () -> changed.binding(KEY, null));
                    long deadline = fixture.clock.read() + BatchDeclarationFixture.LIMIT.toNanos();
                    checkSettings(
                            changed,
                            "scope",
                            Math.min(BatchDeclarationFixture.INPUT.size(), width),
                            policy,
                            "after",
                            deadline);
                    checkSettings(untouched, "scope", 1, JoinPolicy.FAIL_FAST, "original", deadline);
                }
            }
        }
    }

    private static void checkSettings(
            BatchStart start, String name, int parallelism, JoinPolicy policy, String binding, long deadline) {
        IllegalStateException failure = new IllegalStateException();
        List<Integer> widths = new ArrayList<>();
        List<Long> deadlines = new ArrayList<>();
        List<String> bindings = new ArrayList<>();
        TaskBatchResult<Integer> result = start.map(BatchDeclarationFixture.INPUT, i -> {
                    MultiTaskContext unit =
                            verifyNotNull(TaskExecutionContext.current()).multiTaskContext();
                    widths.add(unit.effectiveParallelism());
                    deadlines.add(unit.deadlineNanos());
                    assertEquals(deadline, unit.cancellationToken().deadlineNanos());
                    bindings.add(KEY.find().orElse("none"));
                    if (i == 1) {
                        throw failure;
                    }
                    return i;
                })
                .runAll();
        int entered = policy == JoinPolicy.FAIL_FAST ? 1 : BatchDeclarationFixture.INPUT.size();
        assertEquals(Collections.nCopies(entered, parallelism), widths);
        assertEquals(Collections.nCopies(entered, deadline), deadlines);
        assertEquals(Collections.nCopies(entered, binding), bindings);
        assertSame(failure, result.termination().failure());
        assertEquals(name, result.completions().get(0).taskName());
    }
}
