package io.github.monadrome.parallelinscope.assurance;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ExecutorWaitReport;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class ParRaceKContractCandidatesTest {

    private static final Duration NORMAL_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration CLOSE_GRACE = Duration.ofSeconds(5);
    private static final long WAIT_SECONDS = 10;

    private final List<ParRuntime> runtimes = new ArrayList<>();
    private final List<ExecutorService> executors = new ArrayList<>();
    private final List<Runnable> cleanupActions = new ArrayList<>();

    @AfterEach
    void closeRuntimeAndExecutors() throws InterruptedException {
        cleanupActions.forEach(Runnable::run);
        runtimes.forEach(ParRuntime::close);
        executors.forEach(ExecutorService::shutdownNow);
        for (ExecutorService executor : executors) {
            executor.awaitTermination(5, SECONDS);
        }
    }

    // Covers C-001.
    @Test
    void contractTdd001_rejectsInvalidRaceShapeBeforeExecutionOrSubscription() {
        ExecutorService executor = track(Executors.newFixedThreadPool(2));
        ParRuntime runtime = build(ParRuntime.builder().register(ParId.of("validation-shape"), executor));
        Par par = runtime.par(ParId.of("validation-shape"));
        AtomicInteger calls = new AtomicInteger();
        Function<Integer, Integer> function = value -> {
            calls.incrementAndGet();
            return value;
        };

        TrackingFuture<Void> nullElementsSignal = new TrackingFuture<>();
        BatchOptions nullElementsOptions = options("null-elements").cancelOn(nullElementsSignal);
        assertRejectedBeforeExecution(
                IllegalArgumentException.class,
                () -> par.raceK(1, null, function, nullElementsOptions),
                calls,
                nullElementsSignal);

        TrackingFuture<Void> emptySignal = new TrackingFuture<>();
        BatchOptions emptyOptions = options("empty-elements").cancelOn(emptySignal);
        assertRejectedBeforeExecution(
                IllegalArgumentException.class,
                () -> par.raceK(1, List.of(), function, emptyOptions),
                calls,
                emptySignal);

        TrackingFuture<Void> lowKSignal = new TrackingFuture<>();
        BatchOptions lowKOptions = options("low-k").cancelOn(lowKSignal);
        assertRejectedBeforeExecution(
                IllegalArgumentException.class,
                () -> par.raceK(0, List.of(1), function, lowKOptions),
                calls,
                lowKSignal);

        TrackingFuture<Void> highKSignal = new TrackingFuture<>();
        BatchOptions highKOptions = options("high-k").cancelOn(highKSignal);
        assertRejectedBeforeExecution(
                IllegalArgumentException.class,
                () -> par.raceK(2, List.of(1), function, highKOptions),
                calls,
                highKSignal);

        TrackingFuture<Void> awaitAllSignal = new TrackingFuture<>();
        BatchOptions awaitAllOptions = options("await-all")
                .joinPolicy(JoinPolicy.AWAIT_ALL)
                .cancelOn(awaitAllSignal);
        assertRejectedBeforeExecution(
                IllegalArgumentException.class,
                () -> par.raceK(1, List.of(1), function, awaitAllOptions),
                calls,
                awaitAllSignal);
    }

    // Covers C-001.
    @Test
    void contractTdd002_rejectsNullCollaboratorsAndElementsBeforeExecution() {
        ExecutorService executor = track(Executors.newFixedThreadPool(2));
        ParRuntime runtime = build(ParRuntime.builder().register(ParId.of("validation-null"), executor));
        Par par = runtime.par(ParId.of("validation-null"));
        AtomicInteger calls = new AtomicInteger();
        Function<Integer, Integer> function = value -> {
            calls.incrementAndGet();
            return value;
        };

        TrackingFuture<Void> nullFunctionSignal = new TrackingFuture<>();
        BatchOptions nullFunctionOptions = options("null-function").cancelOn(nullFunctionSignal);
        assertThatThrownBy(() -> par.raceK(
                        1,
                        List.of(1),
                        (Function<Integer, Integer>) null,
                        nullFunctionOptions))
                .isInstanceOf(NullPointerException.class);
        assertThat(nullFunctionSignal.listenerRegistrations()).isZero();

        TrackingFuture<Void> nullElementSignal = new TrackingFuture<>();
        BatchOptions nullElementOptions = options("null-element").cancelOn(nullElementSignal);
        List<Integer> elementsWithNull = Arrays.asList(1, null);
        assertThatThrownBy(() -> par.raceK(1, elementsWithNull, function, nullElementOptions))
                .isInstanceOf(NullPointerException.class);
        assertThat(nullElementSignal.listenerRegistrations()).isZero();

        assertThatThrownBy(() -> par.raceK(1, List.of(1), function, null))
                .isInstanceOf(NullPointerException.class);
        assertThat(calls).hasValue(0);
    }

    // Covers C-002.
    @Test
    void contractTdd003_rejectsInheritedTimeoutOutsideScopedTask() {
        ExecutorService executor = track(Executors.newSingleThreadExecutor());
        ParRuntime runtime = build(ParRuntime.builder().register(ParId.of("inheritance"), executor));
        Par par = runtime.par(ParId.of("inheritance"));
        AtomicInteger calls = new AtomicInteger();

        assertThatThrownBy(() -> par.raceK(
                        1,
                        List.of(1),
                        value -> {
                            calls.incrementAndGet();
                            return value;
                        },
                        BatchOptions.inheritTimeout("orphan-race")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(calls).hasValue(0);
    }

    // Covers C-003.
    @Test
    void contractTdd004_rejectsRaceAfterRuntimeCloseWithoutExecution() {
        ExecutorService executor = track(Executors.newSingleThreadExecutor());
        ParRuntime runtime = build(ParRuntime.builder().register(ParId.of("closed"), executor));
        Par par = runtime.par(ParId.of("closed"));
        AtomicInteger calls = new AtomicInteger();
        runtime.close();

        assertThatThrownBy(() -> par.raceK(
                        1,
                        List.of(1),
                        value -> {
                            calls.incrementAndGet();
                            return value;
                        },
                        options("closed-race")))
                .isInstanceOf(IllegalStateException.class);
        assertThat(calls).hasValue(0);
    }

    // Covers C-004 and C-010.
    @Test
    void contractTdd005_parallelismBelowKStillWinsWithoutExceedingWindow() throws Exception {
        ExecutorService executor = track(Executors.newFixedThreadPool(4));
        ParRuntime runtime = build(ParRuntime.builder().register(ParId.of("parallelism"), executor));
        Par par = runtime.par(ParId.of("parallelism"));
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maximumActive = new AtomicInteger();
        CyclicBarrier firstWindow = new CyclicBarrier(2);

        BatchRaceResult<Integer> result = par.raceK(
                3,
                List.of(1, 2, 3),
                value -> {
                    int nowActive = active.incrementAndGet();
                    maximumActive.accumulateAndGet(nowActive, Math::max);
                    try {
                        if (value <= 2) {
                            await(firstWindow, "first parallelism window");
                        }
                        return value;
                    } finally {
                        active.decrementAndGet();
                    }
                },
                options("parallelism-below-k").parallelism(2));

        assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.SUCCESS);
        assertThat(result.termination().successful()).isTrue();
        assertThat(result.winnerIndices()).hasSize(3).containsExactlyInAnyOrder(0, 1, 2);
        assertThat(maximumActive).hasValue(2);
        assertWinnerAlignment(result);
    }

    // Covers C-010, C-012, and C-016.
    @Test
    void contractTdd006_toleratesReachableMissAndKeepsInputOrderedResults() throws Exception {
        ExecutorService executor = track(Executors.newFixedThreadPool(2));
        ParRuntime runtime = build(ParRuntime.builder().register(ParId.of("tolerated-miss"), executor));
        Par par = runtime.par(ParId.of("tolerated-miss"));
        IllegalStateException miss = new IllegalStateException("expected tolerated miss");
        CountDownLatch secondCandidateStarted = new CountDownLatch(1);
        CountDownLatch refillCandidateStarted = new CountDownLatch(1);

        BatchRaceResult<String> result = par.raceK(
                2,
                List.of(0, 1, 2),
                index -> {
                    if (index == 0) {
                        await(secondCandidateStarted, "second initial candidate");
                        throw miss;
                    }
                    if (index == 1) {
                        secondCandidateStarted.countDown();
                        await(refillCandidateStarted, "refill after tolerated miss");
                        return "one";
                    }
                    refillCandidateStarted.countDown();
                    return "two";
                },
                options("tolerated-miss-race").parallelism(2));

        assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.SUCCESS);
        assertThat(result.termination().successful()).isTrue();
        assertThat(result.results()).hasSize(3);
        assertThat(resultKinds(result)).containsExactly(
                TaskTermination.Kind.FAILED,
                TaskTermination.Kind.SUCCESS,
                TaskTermination.Kind.SUCCESS);
        assertThat(result.results().get(0).failureCause().cause()).isSameAs(miss);
        assertThat(result.results().get(1).valueOrThrow()).isEqualTo("one");
        assertThat(result.results().get(2).valueOrThrow()).isEqualTo("two");
        assertThat(result.winnerIndices()).hasSize(2).containsExactlyInAnyOrder(1, 2);
        assertThat(result.winnerValuesOrThrow()).containsExactlyInAnyOrder("one", "two");
        assertWinnerAlignment(result);
    }

    // Covers C-010 and C-011.
    @Test
    void contractTdd007_countsRepeatedPositionsAndSuccessfulNullsIndependently() throws Exception {
        ExecutorService executor = track(Executors.newFixedThreadPool(3));
        ParRuntime runtime = build(ParRuntime.builder().register(ParId.of("counting"), executor));
        Par par = runtime.par(ParId.of("counting"));
        AtomicInteger calls = new AtomicInteger();

        BatchRaceResult<String> result = par.raceK(
                3,
                List.of("same", "same", "same"),
                ignored -> {
                    calls.incrementAndGet();
                    return null;
                },
                options("null-winners").parallelism(3));

        assertThat(calls).hasValue(3);
        assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.SUCCESS);
        assertThat(result.winnerIndices()).hasSize(3).doesNotHaveDuplicates().containsExactlyInAnyOrder(0, 1, 2);
        assertThat(result.winnerValuesOrThrow())
                .hasSize(3)
                .allSatisfy(value -> assertThat(value).isNull());
        assertThat(result.results())
                .allSatisfy(candidate -> assertThat(candidate.termination().kind())
                        .isEqualTo(TaskTermination.Kind.SUCCESS));
        assertWinnerAlignment(result);
    }

    // Covers C-013 and C-021.
    @Test
    void contractTdd008_decidingFailureEndsUnwinnableRaceAndInterruptsLoser() {
        ExecutorService executor = track(Executors.newFixedThreadPool(3));
        ParRuntime runtime = build(ParRuntime.builder().register(ParId.of("unwinnable"), executor));
        Par par = runtime.par(ParId.of("unwinnable"));
        IllegalArgumentException firstMiss = new IllegalArgumentException("first miss");
        IllegalStateException decidingMiss = new IllegalStateException("deciding miss");
        CountDownLatch secondMissStarted = new CountDownLatch(1);
        CountDownLatch runningLoserStarted = new CountDownLatch(1);
        CountDownLatch runningLoserInterrupted = new CountDownLatch(1);
        CountDownLatch releaseRunningLoser = new CountDownLatch(1);
        releaseOnCleanup(releaseRunningLoser);

        BatchRaceResult<String> result = par.raceK(
                2,
                List.of(0, 1, 2),
                index -> {
                    if (index == 0) {
                        await(secondMissStarted, "second miss candidate");
                        throw firstMiss;
                    }
                    if (index == 1) {
                        secondMissStarted.countDown();
                        await(runningLoserStarted, "running loser refill");
                        throw decidingMiss;
                    }
                    runningLoserStarted.countDown();
                    try {
                        if (!releaseRunningLoser.await(20, SECONDS)) {
                            throw new AssertionError("running loser was neither interrupted nor released");
                        }
                        return "released";
                    } catch (InterruptedException expected) {
                        runningLoserInterrupted.countDown();
                        return "late";
                    }
                },
                options("unwinnable-race").parallelism(2).closeGrace(CLOSE_GRACE));

        await(runningLoserInterrupted, "unwinnable loser interruption");
        assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.FAILED);
        assertThat(result.termination().failure()).isSameAs(decidingMiss);
        assertThat(result.termination().failureCause().kind()).isEqualTo(FailureCause.Kind.USER_CODE_FAILURE);
        assertThat(result.winnerIndices()).isEmpty();
        assertThat(catchThrowable(result::winnerValuesOrThrow)).isSameAs(decidingMiss);
        assertThat(resultKinds(result)).containsExactly(
                TaskTermination.Kind.FAILED,
                TaskTermination.Kind.FAILED,
                TaskTermination.Kind.CANCELLED);
        assertThat(result.results().get(2).cancellationReason().kind())
                .isEqualTo(CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
    }

    // Covers C-013.
    @Test
    void contractTdd009_wrapsCheckedDecidingFailureInCompletionException() {
        ExecutorService executor = track(Executors.newSingleThreadExecutor());
        ParRuntime runtime = build(ParRuntime.builder().register(ParId.of("checked-failure"), executor));
        Par par = runtime.par(ParId.of("checked-failure"));
        Exception checked = new Exception("checked deciding miss");

        BatchRaceResult<String> result = par.raceK(
                1,
                List.of(1),
                ignored -> ParRaceKContractCandidatesTest.<String, RuntimeException>sneakyThrow(checked),
                options("checked-failure-race"));

        assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.FAILED);
        assertThat(result.termination().failure()).isSameAs(checked);
        Throwable thrown = catchThrowable(result::winnerValuesOrThrow);
        assertThat(thrown).isInstanceOf(CompletionException.class);
        assertThat(thrown.getCause()).isSameAs(checked);
    }

    // Covers C-013.
    @Test
    void contractTdd010_classifiesDecidingSubmissionRejection() {
        ExecutorService executor = track(Executors.newSingleThreadExecutor());
        ParRuntime runtime = build(ParRuntime.builder().register(ParId.of("rejection"), executor));
        Par par = runtime.par(ParId.of("rejection"));
        AtomicInteger calls = new AtomicInteger();
        executor.shutdown();

        BatchRaceResult<Integer> result = par.raceK(
                1,
                List.of(1),
                value -> {
                    calls.incrementAndGet();
                    return value;
                },
                options("rejected-race"));

        assertThat(calls).hasValue(0);
        assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.FAILED);
        assertThat(result.termination().failureCause().kind())
                .isEqualTo(FailureCause.Kind.SUBMISSION_REJECTED);
        Throwable rejection = result.termination().failure();
        assertThat(rejection).isInstanceOf(RejectedExecutionException.class);
        assertThat(catchThrowable(result::winnerValuesOrThrow)).isSameAs(rejection);
        assertThat(result.results().get(0).failureCause().kind())
                .isEqualTo(FailureCause.Kind.SUBMISSION_REJECTED);
    }

    // Covers C-014.
    @Test
    void contractTdd011_cancelOnStopsRaceWithCallerAttribution() throws Exception {
        ExecutorService raceExecutor = track(Executors.newFixedThreadPool(2));
        ExecutorService callerExecutor = track(Executors.newSingleThreadExecutor());
        ParRuntime runtime = build(ParRuntime.builder().register(ParId.of("cancel-on"), raceExecutor));
        Par par = runtime.par(ParId.of("cancel-on"));
        SettableFuture<Void> stop = SettableFuture.create();
        CountDownLatch candidatesStarted = new CountDownLatch(2);
        CountDownLatch candidatesInterrupted = new CountDownLatch(2);
        CountDownLatch releaseCandidates = new CountDownLatch(1);
        releaseOnCleanup(releaseCandidates);

        Future<BatchRaceResult<String>> pending = callerExecutor.submit(() -> par.raceK(
                2,
                List.of(1, 2),
                ignored -> {
                    candidatesStarted.countDown();
                    try {
                        if (!releaseCandidates.await(20, SECONDS)) {
                            throw new AssertionError("cancelOn candidate was not stopped");
                        }
                        return "released";
                    } catch (InterruptedException expected) {
                        candidatesInterrupted.countDown();
                        return "late";
                    }
                },
                options("cancel-on-race")
                        .parallelism(2)
                        .cancelOn(stop)
                        .closeGrace(CLOSE_GRACE)));

        await(candidatesStarted, "cancelOn candidates");
        assertThat(stop.set(null)).isTrue();
        BatchRaceResult<String> result = pending.get(WAIT_SECONDS, SECONDS);

        await(candidatesInterrupted, "cancelOn interruption");
        assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
        assertThat(result.termination().cancellationReason().kind())
                .isEqualTo(CancellationReason.Kind.CANCELLED_BY_CALLER);
        assertThat(result.winnerIndices()).isEmpty();
        assertThatThrownBy(result::winnerValuesOrThrow).isInstanceOf(CancellationException.class);
    }

    // Covers C-014.
    @Test
    void contractTdd012_deadlineStopsRaceWithDeadlineAttribution() {
        ExecutorService executor = track(Executors.newFixedThreadPool(2));
        ParRuntime runtime = build(ParRuntime.builder().register(ParId.of("deadline"), executor));
        Par par = runtime.par(ParId.of("deadline"));
        CountDownLatch candidatesStarted = new CountDownLatch(2);
        CountDownLatch candidatesInterrupted = new CountDownLatch(2);
        CountDownLatch releaseCandidates = new CountDownLatch(1);
        releaseOnCleanup(releaseCandidates);

        BatchRaceResult<String> result = par.raceK(
                2,
                List.of(1, 2),
                ignored -> {
                    candidatesStarted.countDown();
                    try {
                        if (!releaseCandidates.await(20, SECONDS)) {
                            throw new AssertionError("deadline candidate was not stopped");
                        }
                        return "released";
                    } catch (InterruptedException expected) {
                        candidatesInterrupted.countDown();
                        return "late";
                    }
                },
                BatchOptions.timeout("deadline-race", Duration.ofSeconds(1))
                        .parallelism(2)
                        .closeGrace(CLOSE_GRACE));

        assertThat(candidatesStarted.getCount()).isZero();
        await(candidatesInterrupted, "deadline interruption");
        assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
        assertThat(result.termination().cancellationReason().kind())
                .isEqualTo(CancellationReason.Kind.DEADLINE_EXCEEDED);
        assertThat(result.winnerIndices()).isEmpty();
        assertThatThrownBy(result::winnerValuesOrThrow).isInstanceOf(CancellationException.class);
    }

    // Covers C-014.
    @Test
    void contractTdd013_enclosingScopeCancellationStopsNestedRace() throws Exception {
        ExecutorService outerExecutor = track(Executors.newSingleThreadExecutor());
        ExecutorService innerExecutor = track(Executors.newFixedThreadPool(2));
        ExecutorService callerExecutor = track(Executors.newSingleThreadExecutor());
        ParRuntime runtime = build(ParRuntime.builder()
                .register(ParId.of("outer-parent"), outerExecutor)
                .register(ParId.of("inner-child"), innerExecutor));
        Par outerPar = runtime.par(ParId.of("outer-parent"));
        Par innerPar = runtime.par(ParId.of("inner-child"));
        SettableFuture<Void> parentStop = SettableFuture.create();
        CountDownLatch innerCandidatesStarted = new CountDownLatch(2);
        CountDownLatch releaseInnerCandidates = new CountDownLatch(1);
        CountDownLatch nestedReturned = new CountDownLatch(1);
        AtomicReference<BatchRaceResult<String>> nestedResult = new AtomicReference<>();
        releaseOnCleanup(releaseInnerCandidates);

        Future<TaskBatchResult<String>> outerCall = callerExecutor.submit(() -> outerPar.map(
                List.of(1),
                ignored -> {
                    BatchRaceResult<String> result = innerPar.raceK(
                            2,
                            List.of(1, 2),
                            child -> {
                                innerCandidatesStarted.countDown();
                                try {
                                    if (!releaseInnerCandidates.await(20, SECONDS)) {
                                        throw new AssertionError("nested candidate was not stopped by parent");
                                    }
                                    return "released";
                                } catch (InterruptedException expected) {
                                    return "late";
                                }
                            },
                            BatchOptions.inheritTimeout("nested-parent-stop")
                                    .parallelism(2)
                                    .closeGrace(CLOSE_GRACE));
                    nestedResult.set(result);
                    nestedReturned.countDown();
                    return "outer-late";
                },
                options("outer-cancelled-scope")
                        .cancelOn(parentStop)
                        .closeGrace(CLOSE_GRACE)));

        await(innerCandidatesStarted, "nested candidates under enclosing scope");
        assertThat(parentStop.set(null)).isTrue();
        TaskBatchResult<String> outerResult = outerCall.get(WAIT_SECONDS, SECONDS);
        await(nestedReturned, "nested race return after parent cancellation");

        assertThat(outerResult.termination().kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
        assertThat(outerResult.termination().cancellationReason().kind())
                .isEqualTo(CancellationReason.Kind.CANCELLED_BY_CALLER);
        BatchRaceResult<String> innerResult = nestedResult.get();
        assertThat(innerResult).isNotNull();
        assertThat(innerResult.termination().kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
        assertThat(innerResult.termination().cancellationReason().kind())
                .isEqualTo(CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        assertThatThrownBy(innerResult::winnerValuesOrThrow).isInstanceOf(CancellationException.class);
    }

    // Covers C-015, C-020, and C-025.
    @Test
    void contractTdd014_freezesWinWhileInterruptIgnoringLoserRemainsUnexited() throws Exception {
        ExecutorService executor = track(Executors.newFixedThreadPool(2));
        ParRuntime runtime = build(ParRuntime.builder().register(ParId.of("frozen"), executor));
        Par par = runtime.par(ParId.of("frozen"));
        CountDownLatch loserStarted = new CountDownLatch(1);
        CountDownLatch loserInterrupted = new CountDownLatch(1);
        CountDownLatch releaseLoser = new CountDownLatch(1);
        CountDownLatch loserExited = new CountDownLatch(1);
        releaseOnCleanup(releaseLoser);

        BatchRaceResult<String> result = par.raceK(
                1,
                List.of(0, 1),
                index -> {
                    if (index == 0) {
                        await(loserStarted, "interrupt-ignoring loser start");
                        return "winner";
                    }
                    loserStarted.countDown();
                    ignoreInterruptsUntilReleased(releaseLoser, loserInterrupted, "interrupt-ignoring loser");
                    loserExited.countDown();
                    return "late-success";
                },
                options("frozen-race")
                        .parallelism(2)
                        .closeGrace(Duration.ZERO));

        await(loserInterrupted, "winner cancellation interrupt");
        assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.SUCCESS);
        assertThat(result.winnerIndices()).containsExactly(0);
        assertThat(result.winnerValuesOrThrow()).containsExactly("winner");
        assertThat(resultKinds(result)).containsExactly(
                TaskTermination.Kind.SUCCESS,
                TaskTermination.Kind.CANCELLED);
        assertThat(result.results().get(1).cancellationReason().kind())
                .isEqualTo(CancellationReason.Kind.QUORUM_REACHED);
        assertThat(result.executionExitConfirmed()).isFalse();
        assertThat(result.unexitedExecutions()).containsEntry("frozen-race", 1);

        ScopeTermination.Kind frozenTermination = result.termination().kind();
        List<Integer> frozenWinners = List.copyOf(result.winnerIndices());
        List<TaskTermination.Kind> frozenKinds = resultKinds(result);
        CancellationReason.Kind frozenLoserReason = result.results().get(1).cancellationReason().kind();

        releaseLoser.countDown();
        await(loserExited, "late loser physical exit");
        runtime.close();
        assertThat(runtime.awaitQuiescence(Duration.ofSeconds(WAIT_SECONDS))).isTrue();

        assertThat(result.termination().kind()).isEqualTo(frozenTermination);
        assertThat(result.winnerIndices()).isEqualTo(frozenWinners);
        assertThat(resultKinds(result)).isEqualTo(frozenKinds);
        assertThat(result.results().get(1).cancellationReason().kind()).isEqualTo(frozenLoserReason);
    }

    // Covers C-020 and C-022.
    @Test
    void contractTdd015_doesNotHandoffCandidatesAfterWinningDecision() {
        RejectAfterFirstExecutor executor = track(new RejectAfterFirstExecutor());
        ParRuntime runtime = build(ParRuntime.builder().register(ParId.of("handoff"), executor));
        Par par = runtime.par(ParId.of("handoff"));
        AtomicInteger functionCalls = new AtomicInteger();

        BatchRaceResult<Integer> result = par.raceK(
                1,
                List.of(10, 20, 30),
                value -> {
                    functionCalls.incrementAndGet();
                    return value;
                },
                options("no-post-decision-handoff").parallelism(1));

        assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.SUCCESS);
        assertThat(result.winnerIndices()).containsExactly(0);
        assertThat(functionCalls).hasValue(1);
        assertThat(executor.handoffs()).isEqualTo(1);
        assertThat(resultKinds(result)).containsExactly(
                TaskTermination.Kind.SUCCESS,
                TaskTermination.Kind.CANCELLED,
                TaskTermination.Kind.CANCELLED);
        assertThat(result.results().subList(1, 3)).allSatisfy(loser -> {
            assertThat(loser.cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.QUORUM_REACHED);
            assertThat(loser.failureCause()).isNull();
        });
    }

    // Covers C-023.
    @Test
    void contractTdd016_propagatesLoserCancellationIntoNestedDirectScope() {
        ExecutorService outerExecutor = track(Executors.newFixedThreadPool(2));
        ExecutorService directExecutor = track(MoreExecutors.newDirectExecutorService());
        ParRuntime runtime = build(ParRuntime.builder()
                .register(ParId.of("outer-race"), outerExecutor)
                .register(ParId.of("direct-child"), directExecutor));
        Par outerPar = runtime.par(ParId.of("outer-race"));
        Par directPar = runtime.par(ParId.of("direct-child"));
        CountDownLatch childStarted = new CountDownLatch(1);
        CountDownLatch childInterrupted = new CountDownLatch(1);
        CountDownLatch releaseChild = new CountDownLatch(1);
        CountDownLatch nestedReturned = new CountDownLatch(1);
        AtomicReference<TaskBatchResult<String>> nestedResult = new AtomicReference<>();
        releaseOnCleanup(releaseChild);

        BatchRaceResult<String> outerResult = outerPar.raceK(
                1,
                List.of(0, 1),
                index -> {
                    if (index == 1) {
                        await(childStarted, "direct nested child start");
                        return "winner";
                    }
                    TaskBatchResult<String> childResult = directPar.map(
                            List.of("child"),
                            ignored -> {
                                childStarted.countDown();
                                try {
                                    if (!releaseChild.await(20, SECONDS)) {
                                        throw new AssertionError("direct child was not cancelled");
                                    }
                                    return "released";
                                } catch (InterruptedException expected) {
                                    childInterrupted.countDown();
                                    return "late-child";
                                }
                            },
                            BatchOptions.inheritTimeout("direct-nested-batch").closeGrace(CLOSE_GRACE));
                    nestedResult.set(childResult);
                    nestedReturned.countDown();
                    return "late-loser";
                },
                options("outer-race-with-direct-child")
                        .parallelism(2)
                        .closeGrace(CLOSE_GRACE));

        await(childInterrupted, "direct nested child interruption");
        await(nestedReturned, "direct nested scope return");
        assertThat(outerResult.termination().kind()).isEqualTo(ScopeTermination.Kind.SUCCESS);
        assertThat(outerResult.winnerIndices()).containsExactly(1);
        assertThat(outerResult.results().get(0).cancellationReason().kind())
                .isEqualTo(CancellationReason.Kind.QUORUM_REACHED);

        TaskBatchResult<String> childResult = nestedResult.get();
        assertThat(childResult).isNotNull();
        assertThat(childResult.termination().kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
        assertThat(childResult.termination().cancellationReason().kind())
                .isEqualTo(CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        assertThat(childResult.results().get(0).cancellationReason().kind())
                .isEqualTo(CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
    }

    // Covers C-024.
    @Test
    void contractTdd017_lateDeadlineCannotReplaceWinOrLoserAttribution() {
        ExecutorService raceExecutor = track(Executors.newFixedThreadPool(2));
        ScheduledExecutorService timer = track(Executors.newSingleThreadScheduledExecutor());
        ParRuntime runtime = build(ParRuntime.builder().register(ParId.of("late-deadline"), raceExecutor));
        Par par = runtime.par(ParId.of("late-deadline"));
        Duration timeout = Duration.ofSeconds(2);
        CountDownLatch loserStarted = new CountDownLatch(1);
        CountDownLatch loserInterrupted = new CountDownLatch(1);
        CountDownLatch releaseLoser = new CountDownLatch(1);
        CountDownLatch loserExited = new CountDownLatch(1);
        releaseOnCleanup(releaseLoser);

        BatchRaceResult<String> result = par.raceK(
                1,
                List.of(0, 1),
                index -> {
                    if (index == 0) {
                        await(loserStarted, "late-deadline loser start");
                        return "winner";
                    }
                    loserStarted.countDown();
                    ignoreInterruptsUntilReleased(releaseLoser, loserInterrupted, "late-deadline loser");
                    loserExited.countDown();
                    return "late-success";
                },
                BatchOptions.timeout("late-deadline-race", timeout)
                        .parallelism(2)
                        .closeGrace(Duration.ZERO));

        await(loserInterrupted, "quorum interruption before late deadline");
        CountDownLatch definitelyPastDeadline = new CountDownLatch(1);
        timer.schedule(
                definitelyPastDeadline::countDown,
                timeout.plusMillis(500).toMillis(),
                MILLISECONDS);
        await(definitelyPastDeadline, "time beyond the already won race deadline");

        assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.SUCCESS);
        assertThat(result.winnerIndices()).containsExactly(0);
        assertThat(result.results().get(1).cancellationReason().kind())
                .isEqualTo(CancellationReason.Kind.QUORUM_REACHED);

        releaseLoser.countDown();
        await(loserExited, "late-deadline loser exit");
    }

    // Covers C-026.
    @Test
    void contractTdd018_winDoesNotCancelSourceEnclosingOrUnrelatedScopesOrExecutor() throws Exception {
        ExecutorService raceExecutor = track(Executors.newFixedThreadPool(2));
        ExecutorService outerExecutor = track(Executors.newSingleThreadExecutor());
        ExecutorService unrelatedExecutor = track(Executors.newSingleThreadExecutor());
        ExecutorService callerExecutor = track(Executors.newSingleThreadExecutor());
        ParRuntime runtime = build(ParRuntime.builder()
                .register(ParId.of("boundary-race"), raceExecutor)
                .register(ParId.of("boundary-outer"), outerExecutor)
                .register(ParId.of("boundary-unrelated"), unrelatedExecutor));
        Par racePar = runtime.par(ParId.of("boundary-race"));
        Par outerPar = runtime.par(ParId.of("boundary-outer"));
        Par unrelatedPar = runtime.par(ParId.of("boundary-unrelated"));
        SettableFuture<Void> callerOwnedSignal = SettableFuture.create();
        CountDownLatch unrelatedStarted = new CountDownLatch(1);
        CountDownLatch unrelatedInterrupted = new CountDownLatch(1);
        CountDownLatch releaseUnrelated = new CountDownLatch(1);
        CountDownLatch raceLoserStarted = new CountDownLatch(1);
        CountDownLatch releaseRaceLoser = new CountDownLatch(1);
        releaseOnCleanup(releaseUnrelated);
        releaseOnCleanup(releaseRaceLoser);

        Future<TaskBatchResult<String>> unrelatedCall = callerExecutor.submit(() -> unrelatedPar.map(
                List.of("unrelated"),
                value -> {
                    unrelatedStarted.countDown();
                    try {
                        if (!releaseUnrelated.await(20, SECONDS)) {
                            throw new AssertionError("unrelated scope was not released");
                        }
                        return value;
                    } catch (InterruptedException unexpected) {
                        unrelatedInterrupted.countDown();
                        Thread.currentThread().interrupt();
                        throw new AssertionError("won race interrupted unrelated scope", unexpected);
                    }
                },
                options("unrelated-scope").closeGrace(CLOSE_GRACE)));
        await(unrelatedStarted, "unrelated scope start");

        TaskBatchResult<BatchRaceResult<String>> outerResult = outerPar.map(
                List.of(1),
                ignored -> racePar.raceK(
                        1,
                        List.of(0, 1),
                        index -> {
                            if (index == 0) {
                                await(raceLoserStarted, "boundary race loser start");
                                return "winner";
                            }
                            raceLoserStarted.countDown();
                            try {
                                if (!releaseRaceLoser.await(20, SECONDS)) {
                                    throw new AssertionError("boundary race loser was not cancelled");
                                }
                                return "released";
                            } catch (InterruptedException expected) {
                                return "late-loser";
                            }
                        },
                        BatchOptions.inheritTimeout("boundary-inner-race")
                                .parallelism(2)
                                .cancelOn(callerOwnedSignal)
                                .closeGrace(CLOSE_GRACE)),
                options("boundary-enclosing-scope").closeGrace(CLOSE_GRACE));

        assertThat(outerResult.termination().kind()).isEqualTo(ScopeTermination.Kind.SUCCESS);
        BatchRaceResult<String> raceResult = outerResult.valuesOrThrow().get(0);
        assertThat(raceResult.termination().kind()).isEqualTo(ScopeTermination.Kind.SUCCESS);
        assertThat(callerOwnedSignal.isDone()).isFalse();
        assertThat(callerOwnedSignal.isCancelled()).isFalse();
        assertThat(unrelatedCall.isDone()).isFalse();
        assertThat(unrelatedInterrupted.getCount()).isEqualTo(1);

        TaskBatchResult<String> executorProbe = racePar.map(
                List.of("probe"),
                Function.identity(),
                options("executor-probe"));
        assertThat(executorProbe.termination().kind()).isEqualTo(ScopeTermination.Kind.SUCCESS);
        assertThat(executorProbe.valuesOrThrow()).containsExactly("probe");

        releaseUnrelated.countDown();
        TaskBatchResult<String> unrelatedResult = unrelatedCall.get(WAIT_SECONDS, SECONDS);
        assertThat(unrelatedResult.termination().kind()).isEqualTo(ScopeTermination.Kind.SUCCESS);
        assertThat(unrelatedResult.valuesOrThrow()).containsExactly("unrelated");
    }

    // Covers C-030.
    @Test
    void contractTdd019_nestedRaceRecordsSelfLoopWaitGraphAdmission() throws Exception {
        ExecutorService executor = track(Executors.newFixedThreadPool(2));
        ParId id = ParId.of("self-loop");
        ParRuntime runtime = build(ParRuntime.builder().register(id, executor));
        Par par = runtime.par(id);

        TaskBatchResult<BatchRaceResult<String>> outerResult = par.map(
                List.of("outer"),
                ignored -> par.raceK(
                        1,
                        List.of("inner"),
                        Function.identity(),
                        BatchOptions.inheritTimeout("nested-race-admission")),
                options("outer-map-admission"));

        assertThat(outerResult.termination().kind()).isEqualTo(ScopeTermination.Kind.SUCCESS);
        assertThat(outerResult.valuesOrThrow().get(0).termination().kind())
                .isEqualTo(ScopeTermination.Kind.SUCCESS);
        ExecutorWaitReport report = runtime.executorWaitReport();
        Set<ParId> selfNode = Set.of(id);
        assertThat(report.cyclicComponents()).anySatisfy(component -> {
            assertThat(component.members()).contains(selfNode);
            assertThat(component.cycle()).containsExactly(selfNode);
        });
    }

    // Covers C-032.
    @Test
    void contractTdd020_exposesQuorumReachedVocabularyAndSource() {
        ExecutorService executor = track(Executors.newSingleThreadExecutor());
        build(ParRuntime.builder().register(ParId.of("vocabulary"), executor));

        CancellationReason reason = CancellationReason.quorumReached("candidate-race");

        assertThat(reason.kind()).isEqualTo(CancellationReason.Kind.QUORUM_REACHED);
        assertThat(reason.source()).isEqualTo("candidate-race");
    }

    private static BatchOptions options(String name) {
        return BatchOptions.timeout(name, NORMAL_TIMEOUT);
    }

    private <T extends ExecutorService> T track(T executor) {
        executors.add(executor);
        return executor;
    }

    private ParRuntime build(ParRuntime.Builder builder) {
        ParRuntime runtime = builder.build();
        runtimes.add(runtime);
        return runtime;
    }

    private void releaseOnCleanup(CountDownLatch latch) {
        cleanupActions.add(latch::countDown);
    }

    private static void assertRejectedBeforeExecution(
            Class<? extends Throwable> expected,
            ThrowingCallable invocation,
            AtomicInteger calls,
            TrackingFuture<?> signal) {
        assertThatThrownBy(invocation).isInstanceOf(expected);
        assertThat(calls).hasValue(0);
        assertThat(signal.listenerRegistrations()).isZero();
    }

    private static void await(CountDownLatch latch, String description) {
        try {
            if (!latch.await(WAIT_SECONDS, SECONDS)) {
                throw new AssertionError("timed out waiting for " + description);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while waiting for " + description, interrupted);
        }
    }

    private static void await(CyclicBarrier barrier, String description) {
        try {
            barrier.await(WAIT_SECONDS, SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while waiting for " + description, interrupted);
        } catch (BrokenBarrierException | TimeoutException failedBarrier) {
            throw new AssertionError("failed while waiting for " + description, failedBarrier);
        }
    }

    private static void ignoreInterruptsUntilReleased(
            CountDownLatch release,
            CountDownLatch interruptionObserved,
            String description) {
        long deadline = System.nanoTime() + SECONDS.toNanos(20);
        while (true) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                throw new AssertionError("timed out waiting to release " + description);
            }
            try {
                if (release.await(remaining, NANOSECONDS)) {
                    return;
                }
                throw new AssertionError("timed out waiting to release " + description);
            } catch (InterruptedException ignored) {
                interruptionObserved.countDown();
            }
        }
    }

    private static List<TaskTermination.Kind> resultKinds(BatchRaceResult<?> result) {
        return result.results().stream()
                .map(candidate -> candidate.termination().kind())
                .collect(java.util.stream.Collectors.toList());
    }

    private static <T> void assertWinnerAlignment(BatchRaceResult<T> result) throws ExecutionException {
        List<Integer> indices = result.winnerIndices();
        List<T> values = result.winnerValuesOrThrow();
        assertThat(values).hasSameSizeAs(indices);
        for (int position = 0; position < indices.size(); position++) {
            ImmediateResult<T> candidate = result.results().get(indices.get(position));
            assertThat(candidate.termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);
            assertThat(candidate.valueOrThrow()).isEqualTo(values.get(position));
        }
    }

    @SuppressWarnings("unchecked")
    private static <T, E extends Throwable> T sneakyThrow(Throwable throwable) throws E {
        throw (E) throwable;
    }

    private static final class TrackingFuture<V> implements ListenableFuture<V> {
        private final AtomicInteger listenerRegistrations = new AtomicInteger();

        int listenerRegistrations() {
            return listenerRegistrations.get();
        }

        @Override
        public void addListener(Runnable listener, Executor executor) {
            listenerRegistrations.incrementAndGet();
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            return false;
        }

        @Override
        public boolean isCancelled() {
            return false;
        }

        @Override
        public boolean isDone() {
            return false;
        }

        @Override
        public V get() {
            throw new AssertionError("validation must not read the cancellation source");
        }

        @Override
        public V get(long timeout, TimeUnit unit) throws TimeoutException {
            throw new TimeoutException("validation source is deliberately incomplete");
        }
    }

    private static final class RejectAfterFirstExecutor extends AbstractExecutorService {
        private final ExecutorService delegate = Executors.newSingleThreadExecutor();
        private final AtomicInteger handoffs = new AtomicInteger();

        int handoffs() {
            return handoffs.get();
        }

        @Override
        public void execute(Runnable command) {
            if (handoffs.incrementAndGet() > 1) {
                throw new RejectedExecutionException("post-decision handoff rejected by test executor");
            }
            delegate.execute(command);
        }

        @Override
        public void shutdown() {
            delegate.shutdown();
        }

        @Override
        public List<Runnable> shutdownNow() {
            return delegate.shutdownNow();
        }

        @Override
        public boolean isShutdown() {
            return delegate.isShutdown();
        }

        @Override
        public boolean isTerminated() {
            return delegate.isTerminated();
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
            return delegate.awaitTermination(timeout, unit);
        }
    }
}
