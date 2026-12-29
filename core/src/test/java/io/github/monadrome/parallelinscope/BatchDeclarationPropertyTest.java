package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BatchDeclarationPropertyTest {
    private static final ParId ID = ParId.of("worker");
    private static final Duration LIMIT = Duration.ofSeconds(10);
    private static final ImmutableList<Integer> INPUT = ImmutableList.of(1, 2, 3);
    private final ManualClock clock = new ManualClock();
    private final ExecutorService direct = MoreExecutors.newDirectExecutorService();
    private int handoffs;
    private Runnable firstHandoff = () -> {};
    private final ExecutorService worker = new ForwardingExecutorService() {
        @Override
        protected ExecutorService delegate() {
            return direct;
        }

        @Override
        public void execute(Runnable command) {
            if (handoffs++ == 0) {
                firstHandoff.run();
            }
            command.run();
        }
    };
    private final ParRuntime runtime = ParRuntime.builder()
            .register(ID, worker)
            .ticker(clock.ticker())
            .timeoutScheduler(clock.scheduler())
            .build();
    private final Par par = runtime.par(ID);

    @AfterEach
    void close() {
        runtime.close();
        worker.shutdownNow();
    }

    enum Terminal {
        ALL(ParRuntimeStats.Kind.BATCH),
        COMBINE(ParRuntimeStats.Kind.COMBINED_BATCH),
        RACE(ParRuntimeStats.Kind.RACE);

        private final ParRuntimeStats.Kind kind;

        Terminal(ParRuntimeStats.Kind kind) {
            this.kind = kind;
        }

        <T> Supplier<List<T>> declare(Par par, MappedBatch<T> mapped, int k) {
            switch (this) {
                case COMBINE:
                    CombinedBatch<T, List<T>> combined = mapped.combine(par, values -> values);
                    return () -> combined.runAll().terminalValueOrThrow();
                case RACE:
                    return () -> mapped.raceK(k).winnerValuesOrThrow();
                default:
                    return () -> mapped.runAll().valuesOrThrow();
            }
        }
    }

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

    /** Its estimate and actual iteration can differ at admission. */
    private static final class Input extends AbstractCollection<Integer> {
        final int estimate;
        final List<Integer> values;
        int reads;
        Runnable onRead = () -> {};
        Runnable onCopy = () -> {};

        Input(int estimate, List<Integer> values) {
            this.estimate = estimate;
            this.values = values;
        }

        @Override
        public int size() {
            read();
            return estimate;
        }

        @Override
        public boolean isEmpty() {
            read();
            return false;
        }

        private void read() {
            if (reads++ == 0) {
                onRead.run();
            }
        }

        @Override
        public Iterator<Integer> iterator() {
            read();
            onCopy.run();
            return values.iterator();
        }
    }

    @ParameterizedTest
    @EnumSource(Terminal.class)
    @SuppressWarnings("NullAway")
    void invalidTransitionsPreserveOnlyTheCurrentOwnerStage(Terminal terminal) throws Exception {
        ExecutorService stranger = Executors.newSingleThreadExecutor();
        try (ParRuntime other = ParRuntime.builder().register(ID, worker).build()) {
            for (List<Integer> values : Arrays.asList(null, Collections.<Integer>emptyList(), INPUT)) {
                String input = "values=" + values;
                BatchStart start = par.batch("copy", LIMIT);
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
                assertThrows(NullPointerException.class, () -> mapped.combine(par, null), input);
                assertThrows(
                        IllegalArgumentException.class, () -> mapped.combine(other.par(ID), replies -> replies), input);
                Supplier<List<Integer>> run = terminal.declare(par, mapped, 3);
                if (terminal == Terminal.COMBINE) {
                    assertThrows(IllegalStateException.class, () -> mapped.combine(par, null), input);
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

    @ParameterizedTest
    @EnumSource(Terminal.class)
    void theFirstInputReadAlreadySeesAConsumedDraft(Terminal terminal) {
        for (Exception failure : Arrays.asList(null, new IllegalStateException(), new Exception())) {
            handoffs = 0;
            Signal source = new Signal();
            Input input = new Input(3, INPUT);
            Supplier<List<Integer>> run = terminal.declare(
                    par, par.batch("copy", LIMIT).cancelOn(source).map(input, i -> i), 3);
            assertEquals(0, input.reads);
            assertEquals(0, source.registrations);
            assertEquals(0, handoffs);
            input.onRead = () -> assertThrows(IllegalStateException.class, run::get);
            if (failure == null) {
                assertEquals(INPUT, run.get());
                assertEquals(1, source.registrations);
                assertEquals(terminal == Terminal.COMBINE ? 4 : 3, handoffs);
            } else {
                input.onCopy = () -> PreparedStates.throwUnchecked(failure);
                assertSame(failure, assertThrows(failure.getClass(), run::get));
                assertEquals(0, source.registrations);
                assertEquals(0, handoffs);
            }
            assertTrue(input.reads > 0);
            assertThrows(IllegalStateException.class, run::get);
        }
    }

    @ParameterizedTest
    @EnumSource(Terminal.class)
    void admissionAndCopyFailuresConsumeWithoutRegisteringOrRunning(Terminal terminal) {
        for (int index = 0; index < INPUT.size(); index++) {
            List<Integer> values = new ArrayList<>(INPUT);
            values.set(index, null);
            Signal source = new Signal();
            Supplier<List<Integer>> run = terminal.declare(
                    par, par.batch("null", LIMIT).cancelOn(source).map(values, i -> i), 1);
            assertThrows(NullPointerException.class, run::get, "index=" + index);
            assertThrows(IllegalStateException.class, run::get);
            assertEquals(0, source.registrations);
        }
        for (List<Integer> values : Arrays.asList(INPUT, Collections.<Integer>emptyList(), null)) {
            Supplier<List<Integer>> missing =
                    terminal.declare(par, par.batchInheriting("child").map(values, i -> i), 1);
            assertThrows(IllegalArgumentException.class, missing::get);
            assertThrows(IllegalStateException.class, missing::get);
            Signal source = new Signal();
            Supplier<List<Integer>> empty = terminal.declare(
                    par,
                    par.batch("empty", LIMIT)
                            .cancelOn(source)
                            .map(INPUT.equals(values) ? new Input(1, Collections.emptyList()) : values, i -> i),
                    1);
            if (terminal == Terminal.ALL) {
                assertTrue(empty.get().isEmpty());
            } else {
                assertThrows(IllegalArgumentException.class, empty::get);
            }
            assertEquals(0, source.registrations);
        }
        Input unread = new Input(3, INPUT);
        try (ParRuntime measured = ParRuntime.builder()
                .register(ID, worker)
                .recordScopeLifecycleMetrics()
                .build()) {
            Par entry = measured.par(ID);
            MappedBatch<Integer> mapped = entry.batch("closed", LIMIT).map(unread, i -> i);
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
        assertEquals(0, handoffs);
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void onlyValidationRequiringACopyConsumesTheRaceChoice(JoinPolicy policy) {
        for (int estimate : new int[] {0, 1, 3, 7}) {
            for (int k : new int[] {Integer.MIN_VALUE, 0, 1, 3, 4, Integer.MAX_VALUE}) {
                String description = "estimate=" + estimate + ", k=" + k;
                Signal source = new Signal();
                Input input = new Input(estimate, INPUT);
                handoffs = 0;
                MappedBatch<Integer> mapped = par.batch("race", LIMIT)
                        .cancelOn(source)
                        .parallelism(2)
                        .joinPolicy(policy)
                        .map(input, i -> i);
                if (k < 1 || policy == JoinPolicy.AWAIT_ALL) {
                    assertThrows(IllegalArgumentException.class, () -> mapped.raceK(k), description);
                    assertEquals(0, input.reads, description);
                    assertEquals(0, source.registrations, description);
                    assertEquals(INPUT, mapped.runAll().valuesOrThrow(), description);
                } else if (k > INPUT.size()) {
                    assertThrows(IllegalArgumentException.class, () -> mapped.raceK(k), description);
                    assertTrue(input.reads > 0, description);
                    assertEquals(0, source.registrations, description);
                    assertEquals(0, handoffs, description);
                } else {
                    BatchRaceResult<Integer> result = mapped.raceK(k);
                    assertEquals(INPUT.subList(0, k), result.winnerValuesOrThrow(), description);
                    assertEquals(INPUT.size(), result.results().size(), description);
                    assertEquals(1, source.registrations, description);
                }
                assertThrows(IllegalStateException.class, mapped::runAll, description);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Terminal.class)
    void referencesAreTakenAtAdmissionAndSurviveSourceMutationAtHandoff(Terminal terminal) {
        // A linked list makes any accidental indexed traversal observable.
        @SuppressWarnings("JdkObsolete")
        class Sequential extends LinkedList<Object> {
            int indexedReads;

            @Override
            public Object get(int index) {
                indexedReads++;
                return super.get(index);
            }
        }
        Sequential sequential = new Sequential();
        for (Collection<Object> source : Arrays.asList(sequential, new LinkedHashSet<Object>())) {
            handoffs = 0;
            Object repeated = new Object();
            source.addAll(ImmutableList.of(new Object(), repeated, new Object()));
            Supplier<List<Object>> run = terminal.declare(
                    par,
                    par.batch("copy", LIMIT).parallelism(1).map(source, value -> value),
                    source instanceof List ? 4 : 3);
            source.remove(source.iterator().next());
            source.add(new Object());
            source.add(repeated);
            List<Object> expected = new ArrayList<>(source);
            firstHandoff = source::clear;
            List<Object> actual = run.get();
            assertTrue(source.isEmpty());
            assertEquals(expected.size(), actual.size());
            for (int i = 0; i < expected.size(); i++) {
                assertSame(expected.get(i), actual.get(i));
            }
            assertEquals(0, sequential.indexedReads);
        }
    }

    @ParameterizedTest
    @EnumSource(Terminal.class)
    void copyingConsumesBudgetButDeclarationAndInitialChecksDoNot(Terminal terminal) {
        for (long elapsed : new long[] {0, 9, 10, 11}) {
            Input input = new Input(1, INPUT);
            AtomicInteger entered = new AtomicInteger();
            Supplier<List<Integer>> run = terminal.declare(
                    par,
                    par.batch("copy", LIMIT).map(input, i -> {
                        entered.incrementAndGet();
                        return i;
                    }),
                    3);
            clock.advance(LIMIT);
            input.onRead = () -> clock.advance(LIMIT);
            input.onCopy = () -> clock.advance(Duration.ofSeconds(elapsed));
            if (elapsed < LIMIT.toSeconds()) {
                assertEquals(INPUT, run.get(), "copy seconds=" + elapsed);
                assertEquals(INPUT.size(), entered.get());
            } else {
                assertThrows(java.util.concurrent.CancellationException.class, run::get, "copy seconds=" + elapsed);
                assertEquals(0, entered.get());
            }
        }
    }

    @Test
    @SuppressWarnings("NullAway")
    void shortcutsAndOptionsHaveTheSameDefaultsAndValidation() {
        assertThrows(NullPointerException.class, () -> par.batch(null));
        for (Duration invalid :
                Arrays.asList(null, Duration.ZERO, Duration.ofNanos(-1), Duration.ofSeconds(Long.MIN_VALUE))) {
            Class<? extends RuntimeException> error =
                    invalid == null ? NullPointerException.class : IllegalArgumentException.class;
            assertThrows(error, () -> par.batch("name", invalid));
            assertThrows(error, () -> BatchOptions.timeout("name", invalid));
        }
        for (String name : Arrays.asList(null, "", "   ", "\t\n")) {
            Class<? extends RuntimeException> error =
                    name == null ? NullPointerException.class : IllegalArgumentException.class;
            assertThrows(error, () -> par.batch(name, LIMIT));
            assertThrows(error, () -> par.batchInheriting(name));
            assertThrows(error, () -> BatchOptions.timeout(name, LIMIT));
            assertThrows(error, () -> BatchOptions.inheritTimeout(name));
        }
        String name = "  read  ";
        Duration saturated = Duration.ofSeconds(Long.MAX_VALUE);
        BatchOptions options = BatchOptions.timeout(name, saturated);
        assertNotSame(par.batch(options), par.batch(options));
        clock.advance(Duration.ofSeconds(1));
        for (BatchStart start : ImmutableList.of(par.batch(name, saturated), par.batch(options))) {
            checkSettings(start, name, INPUT.size(), JoinPolicy.FAIL_FAST, "none", Long.MAX_VALUE - 1);
        }
        long parentDeadline = clock.read() + LIMIT.toNanos();
        par.batch("root", LIMIT)
                .map(Collections.singleton(1), ignored -> {
                    clock.advance(Duration.ofSeconds(2));
                    Duration remaining = Duration.ofNanos(parentDeadline - clock.read());
                    for (Duration timeout :
                            ImmutableList.of(Duration.ofNanos(1), Duration.ofSeconds(3), remaining, LIMIT, saturated)) {
                        Duration effective = timeout.compareTo(remaining) < 0 ? timeout : remaining;
                        long deadline = clock.read() + effective.toNanos();
                        for (BatchStart start : ImmutableList.of(
                                par.batch(name, timeout), par.batch(BatchOptions.timeout(name, timeout)))) {
                            checkSettings(start, name, INPUT.size(), JoinPolicy.FAIL_FAST, "none", deadline);
                        }
                    }
                    for (BatchStart start :
                            ImmutableList.of(par.batchInheriting(name), par.batch(BatchOptions.inheritTimeout(name)))) {
                        checkSettings(start, name, INPUT.size(), JoinPolicy.FAIL_FAST, "none", parentDeadline);
                    }
                    return 1;
                })
                .runAll()
                .orThrow();
    }

    private static final ScopeLocal<String> KEY = ScopeLocal.named("key");

    @Test
    @SuppressWarnings("NullAway")
    void successfulWritesBelongOnlyToTheirDraftAndInvalidWritesLeaveThemIntact() {
        BatchOptions original =
                BatchOptions.timeout("scope", LIMIT).parallelism(1).binding(KEY, "original");
        for (int width : new int[] {1, 2, Integer.MAX_VALUE}) {
            for (JoinPolicy policy : JoinPolicy.values()) {
                BatchStart changed = par.batch(original);
                BatchStart untouched = par.batch(original);
                assertSame(
                        changed,
                        changed.parallelism(2).joinPolicy(JoinPolicy.AWAIT_ALL).binding(KEY, "before"));
                assertSame(
                        changed, changed.parallelism(width).joinPolicy(policy).binding(KEY, "after"));
                assertThrows(IllegalArgumentException.class, () -> changed.parallelism(-1));
                assertThrows(NullPointerException.class, () -> changed.joinPolicy(null));
                assertThrows(NullPointerException.class, () -> changed.binding(KEY, null));
                long deadline = clock.read() + LIMIT.toNanos();
                checkSettings(changed, "scope", Math.min(INPUT.size(), width), policy, "after", deadline);
                checkSettings(untouched, "scope", 1, JoinPolicy.FAIL_FAST, "original", deadline);
            }
        }
    }

    private static void checkSettings(
            BatchStart start, String name, int parallelism, JoinPolicy policy, String binding, long deadline) {
        IllegalStateException failure = new IllegalStateException();
        List<Integer> widths = new ArrayList<>();
        List<Long> deadlines = new ArrayList<>();
        List<String> bindings = new ArrayList<>();
        TaskBatchResult<Integer> result = start.map(INPUT, i -> {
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
        int entered = policy == JoinPolicy.FAIL_FAST ? 1 : INPUT.size();
        assertEquals(Collections.nCopies(entered, parallelism), widths);
        assertEquals(Collections.nCopies(entered, deadline), deadlines);
        assertEquals(Collections.nCopies(entered, binding), bindings);
        assertSame(failure, result.termination().failure());
        assertEquals(name, result.completions().get(0).taskName());
    }
}
