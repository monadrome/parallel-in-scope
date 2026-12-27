package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.google.common.base.Verify;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

@Timeout(10)
class RequestCancellationTest {
    private static final ParId WORKER = ParId.of("worker");
    private static final TaskKey<Integer> MEMBER = TaskKey.named("member");
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private final List<ParRuntime> runtimes = new ArrayList<>();
    private final List<ExecutorService> executors = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (ParRuntime runtime : runtimes) {
            runtime.close();
        }
        for (ExecutorService executor : executors) {
            executor.shutdownNow();
        }
    }

    @SuppressWarnings("NullAway")
    @Test
    void batchCancelOnIsValidatedAndPreservedByWithers() {
        ParRuntime runtime = pooledRuntime();
        Par par = runtime.par(WORKER);
        TrackingFuture<Void> source = new TrackingFuture<>();
        BatchOptions base = BatchOptions.timeout("batch", TIMEOUT);
        BatchOptions derived = base.cancelOn(source).parallelism(2).closeGrace(Duration.ZERO);

        assertThatThrownBy(() -> base.cancelOn(null)).isInstanceOf(NullPointerException.class);
        assertThat(source.listeners()).isEmpty();
        assertThat(Arrays.stream(TaskOptions.class.getMethods()).map(method -> method.getName()))
                .doesNotContain("cancelOn");
        assertThat(Arrays.stream(BatchOptions.class.getMethods())
                        .filter(method -> method.getName().equals("cancelOn"))
                        .map(method -> method.getParameterCount()))
                .as("request cancellation always interrupts; there is no interrupt-policy overload")
                .containsExactly(1);
        assertThat(Arrays.stream(GroupStart.class.getMethods())
                        .filter(method -> method.getName().equals("cancelOn"))
                        .map(method -> method.getParameterCount()))
                .containsExactly(1);

        source.succeed(null);
        TerminationAssertions.assertCancelled(
                runSingle(ScopeKind.BATCH, runtime, derived, source, () -> {
                    throw new AssertionError("execution must not run");
                }),
                CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        assertThat(par.batch(base)
                        .map(Collections.singletonList(1), value -> value)
                        .runAll()
                        .valuesOrThrow())
                .containsExactly(1);
        assertThat(source.listeners()).hasSize(1);
    }

    @SuppressWarnings("NullAway")
    @Test
    void groupCancelOnIsValidatedAndFollowsStageRules() {
        ParRuntime runtime = pooledRuntime();
        Par par = runtime.par(WORKER);
        TrackingFuture<Void> source = new TrackingFuture<>();
        GroupStart start = runtime.group("group", TIMEOUT);

        assertThatThrownBy(() -> start.cancelOn(null)).isInstanceOf(NullPointerException.class);
        assertThat(start.cancelOn(source)).isSameAs(start);
        assertThat(source.listeners()).isEmpty();

        GroupStep step = start.par(MEMBER, par, () -> 1);
        assertThatThrownBy(() -> start.cancelOn(source)).isInstanceOf(IllegalStateException.class);
        TerminationAssertions.assertSuccess(step.runAll().resultAt(0).termination());
        assertThat(source.listeners()).hasSize(1);
        assertThat(source.isDone()).isFalse();
    }

    @Test
    void cancelOnFromANonOwnerThreadRegistersNothingAndLeavesTheStageUsable() throws Exception {
        ParRuntime runtime = pooledRuntime();
        Par par = runtime.par(WORKER);
        TrackingFuture<Void> source = new TrackingFuture<>();
        GroupStart start = runtime.group("group", TIMEOUT);
        CountDownLatch attempted = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread other = new Thread(() -> {
            try {
                start.cancelOn(source);
            } catch (Throwable thrown) {
                failure.set(thrown);
            }
            attempted.countDown();
        });
        other.start();
        assertThat(attempted.await(5, TimeUnit.SECONDS)).isTrue();
        other.join(5000);

        assertThat(failure.get()).isInstanceOf(IllegalStateException.class);
        assertThat(source.listeners()).isEmpty();
        assertThat(source.isDone()).isFalse();

        // The owner thread can still use the stage: the rejected call never registered or advanced.
        TerminationAssertions.assertSuccess(start.cancelOn(source)
                .par(MEMBER, par, () -> 1)
                .runAll()
                .resultAt(0)
                .termination());
        assertThat(source.listeners()).hasSize(1);
        assertThat(source.isDone()).isFalse();
        assertSevered(source, 0);
    }

    @ParameterizedTest
    @EnumSource(SourceCompletion.class)
    void precompletedSourceCancelsBatchBeforeExecution(SourceCompletion completion) throws Exception {
        ParRuntime runtime = pooledRuntime();
        TrackingFuture<Void> source = new TrackingFuture<>();
        AtomicInteger executions = new AtomicInteger();
        complete(source, completion);

        TaskTermination<?> outcome = runSingle(ScopeKind.BATCH, runtime, source, () -> {
            executions.incrementAndGet();
            return 1;
        });

        TerminationAssertions.assertCancelled(outcome, CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        assertThat(executions).hasValue(0);
        assertThat(source.listeners()).hasSize(1);
        assertSevered(source, 0);
    }

    @ParameterizedTest
    @EnumSource(SourceCompletion.class)
    void precompletedSourceCancelsGroupBeforeExecution(SourceCompletion completion) throws Exception {
        ParRuntime runtime = pooledRuntime();
        TrackingFuture<Void> source = new TrackingFuture<>();
        AtomicInteger executions = new AtomicInteger();
        complete(source, completion);

        TaskTermination<?> outcome = runSingle(ScopeKind.GROUP, runtime, source, () -> {
            executions.incrementAndGet();
            return 1;
        });

        TerminationAssertions.assertCancelled(outcome, CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        assertThat(executions).hasValue(0);
        assertThat(source.listeners()).hasSize(1);
        assertSevered(source, 0);
    }

    static Stream<Arguments> runningCases() {
        return Stream.of(
                Arguments.of(ScopeKind.BATCH, SourceCompletion.SUCCESS),
                Arguments.of(ScopeKind.GROUP, SourceCompletion.SUCCESS),
                Arguments.of(ScopeKind.BATCH, SourceCompletion.CANCELLED),
                Arguments.of(ScopeKind.BATCH, SourceCompletion.FAILURE));
    }

    @ParameterizedTest
    @MethodSource("runningCases")
    void sourceCompletionInterruptsTheRunningExecution(ScopeKind scope, SourceCompletion completion) throws Exception {
        ParRuntime runtime = pooledRuntime();
        TrackingFuture<Void> source = new TrackingFuture<>();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        AtomicBoolean wasInterrupted = new AtomicBoolean();
        AtomicReference<TaskTermination<?>> outcome = new AtomicReference<>();
        AtomicReference<Throwable> callerFailure = new AtomicReference<>();
        Callable<Integer> taskCode = () -> {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException failure) {
                wasInterrupted.set(true);
                interrupted.countDown();
                Thread.currentThread().interrupt();
            }
            return 1;
        };
        Thread caller = new Thread(() -> {
            try {
                outcome.set(runSingle(scope, runtime, source, taskCode));
            } catch (Throwable failure) {
                callerFailure.set(failure);
            }
        });
        caller.setDaemon(true);
        caller.start();
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            complete(source, completion);
            assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
            caller.join(5000);
        }

        assertThat(caller.isAlive()).isFalse();
        assertThat(callerFailure.get()).isNull();
        TerminationAssertions.assertCancelled(outcome.get(), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        assertThat(wasInterrupted.get()).isTrue();
        assertSevered(source, 0);
    }

    @ParameterizedTest
    @EnumSource(ScopeKind.class)
    void normalCompletionSeversWithoutCompletingTheSource(ScopeKind scope) throws Exception {
        ParRuntime runtime = pooledRuntime();
        TrackingFuture<Void> source = new TrackingFuture<>();

        TaskTermination<?> outcome = runSingle(scope, runtime, source, () -> 1);

        TerminationAssertions.assertSuccess(outcome);
        assertThat(source.isDone()).isFalse();
        assertThat(source.isCancelled()).isFalse();
        assertThat(source.listeners()).hasSize(1);
        assertSevered(source, 0);
    }

    @Test
    void registeringAfterTokenCompletionSeversTheSourceLink() throws Exception {
        CancellationToken token = CancellationToken.create();
        TrackingFuture<Void> source = new TrackingFuture<>();
        token.cancel();

        token.cancelOn(source);

        assertThat(source.listeners()).hasSize(1);
        assertSevered(source, 0);
        assertThat(source.isDone()).isFalse();
    }

    @Test
    void oneSourceCanBeReusedAcrossIndependentExecutions() throws Exception {
        ParRuntime runtime = directRuntime();
        TrackingFuture<Void> source = new TrackingFuture<>();
        AtomicInteger secondExecutions = new AtomicInteger();

        TerminationAssertions.assertSuccess(runSingle(ScopeKind.BATCH, runtime, source, () -> 1));
        source.succeed(null);
        TerminationAssertions.assertCancelled(
                runSingle(ScopeKind.BATCH, runtime, source, () -> {
                    secondExecutions.incrementAndGet();
                    return 2;
                }),
                CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);

        assertThat(secondExecutions).hasValue(0);
        assertThat(source.listeners()).hasSize(2);
        assertSevered(source, 0);
        assertSevered(source, 1);
    }

    @Test
    void emptyExecutionsDoNotRegisterAndMapAndCombineStillRejectsEmptyInput() {
        ParRuntime runtime = directRuntime();
        Par par = runtime.par(WORKER);
        TrackingFuture<Void> source = new TrackingFuture<>();
        source.succeed(null);
        BatchOptions options = BatchOptions.timeout("batch", TIMEOUT).cancelOn(source);

        assertThat(par.batch(options).map(null, value -> value).runAll().valuesOrThrow())
                .isEmpty();
        assertThat(par.batch(options)
                        .map(Collections.emptyList(), value -> value)
                        .runAll()
                        .valuesOrThrow())
                .isEmpty();
        TerminationAssertions.assertScopeSucceeded(
                runtime.group("empty", TIMEOUT).cancelOn(source).runAll().termination());
        assertThatThrownBy(() -> par.batch(options)
                        .map(Collections.emptyList(), value -> value)
                        .combine(par, values -> Objects.requireNonNull(values).size())
                        .runAll())
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(source.listeners()).isEmpty();
    }

    @Test
    void preparationFailureLeavesNoSourceListener() {
        ParRuntime runtime = directRuntime();
        Par par = runtime.par(WORKER);
        TrackingFuture<Void> batchSource = new TrackingFuture<>();
        TrackingFuture<Void> groupSource = new TrackingFuture<>();

        assertThatThrownBy(() -> par.batchInheriting("batch")
                        .cancelOn(batchSource)
                        .map(Collections.singletonList(1), value -> value)
                        .runAll())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> runtime.groupInheriting("group")
                        .cancelOn(groupSource)
                        .par(MEMBER, par, () -> 1)
                        .runAll())
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(batchSource.listeners()).isEmpty();
        assertThat(groupSource.listeners()).isEmpty();
    }

    @Test
    void aRejectedDeadlineAdmissionAfterRegistrationSeversTheSourceLink() throws Exception {
        ParRuntime runtime = rejectingDeadlineRuntime();
        Par par = runtime.par(WORKER);
        TrackingFuture<Void> batchSource = new TrackingFuture<>();
        TrackingFuture<Void> raceSource = new TrackingFuture<>();
        TrackingFuture<Void> groupSource = new TrackingFuture<>();

        assertThatThrownBy(() -> par.batch("batch", TIMEOUT)
                        .cancelOn(batchSource)
                        .map(Collections.singletonList(1), value -> value)
                        .runAll())
                .isInstanceOf(RejectedExecutionException.class)
                .hasMessageContaining("deadline scheduler is shut down");
        assertThatThrownBy(() -> par.batch("race", TIMEOUT)
                        .cancelOn(raceSource)
                        .map(Collections.singletonList(1), value -> value)
                        .raceK(1))
                .isInstanceOf(RejectedExecutionException.class)
                .hasMessageContaining("deadline scheduler is shut down");
        assertThatThrownBy(() -> runtime.group("group", TIMEOUT)
                        .cancelOn(groupSource)
                        .par(MEMBER, par, () -> 1)
                        .runAll())
                .isInstanceOf(RejectedExecutionException.class)
                .hasMessageContaining("deadline scheduler is shut down");

        assertThat(batchSource.isDone()).isFalse();
        assertThat(batchSource.listeners()).hasSize(1);
        assertSevered(batchSource, 0);
        assertThat(raceSource.isDone()).isFalse();
        assertThat(raceSource.listeners()).hasSize(1);
        assertSevered(raceSource, 0);
        assertThat(groupSource.isDone()).isFalse();
        assertThat(groupSource.listeners()).hasSize(1);
        assertSevered(groupSource, 0);
    }

    @Test
    void aLateRequestCannotReattributeCancellationCommittedByFailedGroupAdmission() throws Exception {
        ParRuntime runtime = rejectingDeadlineRuntime();
        TrackingFuture<Void> source = new TrackingFuture<>();
        TaskGroupDefinition definition = new TaskGroupDefinition(
                "rejected",
                Duration.ofMinutes(1),
                ScopeSettings.DEFAULTS.cancelOn(source),
                List.of(new TaskGroupDefinition.Slot(MEMBER, runtime.par(WORKER), TaskOptions.inheritTimeout())),
                null);
        TaskGroupPreparation.RunBindings bindings =
                new TaskGroupPreparation.RunBindings(new Callable<?>[] {() -> 1}, new AdoptedSource[1], null);
        TaskGroup<?> group = runtime.whileOpen(() -> {
            TaskGroup<?> prepared = TaskGroupPreparation.prepare(runtime, definition, bindings);
            completeRequestAtCancellationCommit(prepared, source);
            assertThatThrownBy(() -> prepared.start(runtime, definition))
                    .isInstanceOf(RejectedExecutionException.class)
                    .hasMessageContaining("deadline scheduler is shut down")
                    .hasNoSuppressedExceptions();
            return prepared;
        });

        assertThat(source.listeners()).hasSize(1);
        assertThat(source.isDone()).isTrue();
        TaskGroupReport report = group.convergenceFuture().get(2, TimeUnit.SECONDS);
        TerminationAssertions.assertScopeCancelled(
                report.termination(), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
    }

    // A state listener runs after the token has already detached its request. Complete the
    // signal just after the real commit, while only admission cleanup could have detached it.
    private static void completeRequestAtCancellationCommit(TaskGroup<?> group, TrackingFuture<Void> source) {
        try {
            Field tokenField = TaskGroup.class.getDeclaredField("groupToken");
            tokenField.setAccessible(true);
            Object token = tokenField.get(group);
            Field stateField = CancellationToken.class.getDeclaredField("state");
            stateField.setAccessible(true);
            @SuppressWarnings("unchecked")
            AtomicReference<CancellationToken.State> state =
                    spy((AtomicReference<CancellationToken.State>) stateField.get(token));
            stateField.set(token, state);
            doAnswer(commit -> {
                        boolean won = (boolean) commit.callRealMethod();
                        if (won) {
                            source.succeed(null);
                        }
                        return won;
                    })
                    .when(state)
                    .compareAndSet(CancellationToken.State.RUNNING, CancellationToken.State.CANCELLED);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    @Test
    void aGroupCanDetachAnAdmittedSignalBeforeBindingItsToken() {
        SettableFuture<Void> pending = SettableFuture.create();
        CancellationToken token = CancellationToken.create();
        TaskGroupDefinition definition = new TaskGroupDefinition(
                "audit", TIMEOUT, ScopeSettings.DEFAULTS.cancelOn(pending), Collections.emptyList(), null);

        CancellationToken.RequestCancellationLink link = definition.admitCancellation(token);
        assertThat(link).isNotNull();
        link.sever();
        assertThat(pending.set(null)).isTrue();
        assertThat(token.state()).isEqualTo(CancellationToken.State.RUNNING);
    }

    @Test
    void aCheckedRegistrationFailureSeversTheListenerEvenWhenItWasAlreadyRegistered() {
        CancellationToken token = CancellationToken.create();
        SettableFuture<Void> pending = SettableFuture.create();
        Exception failure = new Exception("registration failed");
        ListenableFuture<Void> signal = PreparedStates.failingSignal(pending, failure);

        assertThatThrownBy(() -> token.cancelOn(signal)).isSameAs(failure);
        assertThat(pending.set(null)).isTrue();
        assertThat(token.state()).isEqualTo(CancellationToken.State.RUNNING);
    }

    @Test
    void aSourceThatRejectsTheListenerAfterRecordingItIsSeveredAndTheFailureRethrown() throws Exception {
        CancellationToken token = CancellationToken.create();
        TrackingFuture<Void> source = new TrackingFuture<Void>().rejectingListeners();

        assertThatThrownBy(() -> token.cancelOn(source))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("source rejected the listener");

        assertThat(token.state()).isEqualTo(CancellationToken.State.RUNNING);
        assertThat(source.isDone()).isFalse();
        assertThat(source.listeners()).hasSize(1);
        assertSevered(source, 0);
    }

    @ParameterizedTest
    @EnumSource(ScopeKind.class)
    void precompletedSourceCancelsDirectInlineExecution(ScopeKind scope) throws Exception {
        ParRuntime runtime = directRuntime();
        TrackingFuture<Void> source = new TrackingFuture<>();
        AtomicInteger executions = new AtomicInteger();
        source.fail(new IllegalStateException("request failed"));

        TaskTermination<?> outcome = runSingle(scope, runtime, source, () -> {
            executions.incrementAndGet();
            return 1;
        });

        TerminationAssertions.assertCancelled(outcome, CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        assertThat(executions).hasValue(0);
        assertSevered(source, 0);
    }

    @Test
    void mapAndCombineSharesTheSameRequestCancellation() throws Exception {
        ParRuntime runtime = directRuntime();
        Par par = runtime.par(WORKER);
        TrackingFuture<Void> source = new TrackingFuture<>();
        AtomicInteger elementExecutions = new AtomicInteger();
        AtomicInteger combiners = new AtomicInteger();
        source.cancel(true);

        BatchCombinedResult<Integer, Integer> result = par.batch("batch", TIMEOUT)
                .cancelOn(source)
                .map(Collections.singletonList(1), value -> {
                    elementExecutions.incrementAndGet();
                    return value;
                })
                .combine(par, values -> {
                    combiners.incrementAndGet();
                    return Objects.requireNonNull(values).size();
                })
                .runAll();

        TerminationAssertions.assertCancelled(
                result.batchResult().results().get(0).termination(), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        assertThat(Verify.verifyNotNull(result.termination().cancellationReason())
                        .kind())
                .isEqualTo(CancellationReason.Kind.CANCELLED_BY_CALLER);
        TerminationAssertions.assertCancelled(
                result.terminalResult().termination(), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        assertThat(elementExecutions).hasValue(0);
        assertThat(combiners).hasValue(0);
        assertThat(source.listeners()).hasSize(1);
        assertSevered(source, 0);
    }

    static Stream<Arguments> ancestorRaces() {
        return Stream.of(
                Arguments.of(AncestorRace.ANCESTOR_CANCEL, CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE),
                Arguments.of(AncestorRace.SOURCE, CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE),
                Arguments.of(AncestorRace.ANCESTOR_TIMEOUT, CancellationReason.Kind.DEADLINE_EXCEEDED));
    }

    @ParameterizedTest
    @MethodSource("ancestorRaces")
    void ancestorAndSourceRacesRetainFirstWinsAttributionAndInterrupt(
            AncestorRace race, CancellationReason.Kind expectedReason) throws Exception {
        ParRuntime runtime = pooledRuntime();
        Par par = runtime.par(WORKER);
        TrackingFuture<Void> source = new TrackingFuture<>();
        AtomicReference<CancellationToken> parentToken = new AtomicReference<>();
        AtomicReference<TaskTermination<?>> childOutcome = new AtomicReference<>();
        AtomicReference<Throwable> callerFailure = new AtomicReference<>();
        CountDownLatch childEntered = new CountDownLatch(1);
        CountDownLatch releaseChild = new CountDownLatch(1);
        CountDownLatch childInterrupted = new CountDownLatch(1);
        AtomicBoolean wasInterrupted = new AtomicBoolean();
        Thread caller = new Thread(() -> {
            try {
                TaskBatchResult<?> unused = par.batch("outer", TIMEOUT)
                        .map(Collections.singletonList(1), ignored -> {
                            TaskExecutionContext current = TaskExecutionContext.current();
                            assertThat(current).isNotNull();
                            parentToken.set(current.multiTaskContext().cancellationToken());
                            childOutcome.set(runSingle(ScopeKind.BATCH, runtime, source, () -> {
                                childEntered.countDown();
                                try {
                                    releaseChild.await();
                                } catch (InterruptedException failure) {
                                    wasInterrupted.set(true);
                                    childInterrupted.countDown();
                                    Thread.currentThread().interrupt();
                                }
                                return 1;
                            }));
                            return 1;
                        })
                        .runAll();
            } catch (Throwable failure) {
                callerFailure.set(failure);
            }
        });
        caller.setDaemon(true);
        caller.start();
        try {
            assertThat(childEntered.await(5, TimeUnit.SECONDS)).isTrue();
            CancellationToken parent = parentToken.get();
            assertThat(parent).isNotNull();
            if (race == AncestorRace.ANCESTOR_CANCEL) {
                parent.cancel();
                source.succeed(null);
            } else if (race == AncestorRace.ANCESTOR_TIMEOUT) {
                parent.timeoutCancel();
                source.succeed(null);
            } else {
                source.succeed(null);
                parent.cancel();
            }
            assertThat(childInterrupted.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            releaseChild.countDown();
            caller.join(5000);
        }

        assertThat(caller.isAlive()).isFalse();
        assertThat(callerFailure.get()).isNull();
        TerminationAssertions.assertCancelled(childOutcome.get(), expectedReason);
        assertThat(wasInterrupted.get()).isTrue();
        assertSevered(source, 0);
    }

    private static TaskTermination<?> runSingle(
            ScopeKind scope, ParRuntime runtime, TrackingFuture<Void> source, Callable<Integer> taskCode) {
        return runSingle(scope, runtime, BatchOptions.timeout("batch", TIMEOUT).cancelOn(source), source, taskCode);
    }

    private static TaskTermination<?> runSingle(
            ScopeKind scope,
            ParRuntime runtime,
            BatchOptions options,
            TrackingFuture<Void> source,
            Callable<Integer> taskCode) {
        Par par = runtime.par(WORKER);
        if (scope == ScopeKind.BATCH) {
            return par.batch(options)
                    .map(Collections.singletonList(1), value -> {
                        try {
                            return taskCode.call();
                        } catch (Exception failure) {
                            throw new RuntimeException(failure);
                        }
                    })
                    .runAll()
                    .results()
                    .get(0)
                    .termination();
        }
        return runtime.group("group", TIMEOUT)
                .cancelOn(source)
                .par(MEMBER, par, taskCode)
                .runAll()
                .resultAt(0)
                .termination();
    }

    private ParRuntime pooledRuntime() {
        return newRuntime(Executors.newFixedThreadPool(4));
    }

    private ParRuntime directRuntime() {
        return newRuntime(MoreExecutors.newDirectExecutorService());
    }

    private ParRuntime rejectingDeadlineRuntime() {
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        ParRuntime runtime = ParRuntime.builder()
                .register(WORKER, executor)
                .timeoutScheduler(new RejectedDeadlineScheduler())
                .build();
        runtimes.add(runtime);
        executors.add(executor);
        return runtime;
    }

    private ParRuntime newRuntime(ExecutorService executor) {
        ParRuntime runtime = ParRuntime.builder().register(WORKER, executor).build();
        runtimes.add(runtime);
        executors.add(executor);
        return runtime;
    }

    private static void complete(TrackingFuture<Void> source, SourceCompletion completion) {
        if (completion == SourceCompletion.SUCCESS) {
            source.succeed(null);
        } else if (completion == SourceCompletion.FAILURE) {
            source.fail(new IllegalStateException("source failed"));
        } else {
            source.cancel(true);
        }
    }

    private static void assertSevered(TrackingFuture<?> source, int listenerIndex) throws Exception {
        Runnable listener = source.listeners().get(listenerIndex);
        Object link = null;
        for (Field field : listener.getClass().getDeclaredFields()) {
            if (CancellationToken.RequestCancellationLink.class.isAssignableFrom(field.getType())) {
                field.setAccessible(true);
                link = field.get(listener);
            }
        }
        assertThat(link).isNotNull();
        Field actionField = CancellationToken.RequestCancellationLink.class.getDeclaredField("cancellationAction");
        actionField.setAccessible(true);
        AtomicReference<?> action = (AtomicReference<?>) actionField.get(link);
        await().atMost(5, TimeUnit.SECONDS).until(() -> action.get() == null);
    }

    enum ScopeKind {
        BATCH,
        GROUP
    }

    enum SourceCompletion {
        SUCCESS,
        FAILURE,
        CANCELLED
    }

    enum AncestorRace {
        ANCESTOR_CANCEL,
        SOURCE,
        ANCESTOR_TIMEOUT
    }

    private static final class TrackingFuture<T> implements ListenableFuture<T> {
        private final SettableFuture<T> delegate = SettableFuture.create();
        private final List<Runnable> listeners = new ArrayList<>();
        private boolean rejectListeners;

        /** Opt-in failure mode: record the listener, then refuse it instead of registering it. */
        TrackingFuture<T> rejectingListeners() {
            rejectListeners = true;
            return this;
        }

        @Override
        public void addListener(Runnable listener, Executor executor) {
            listeners.add(listener);
            if (rejectListeners) {
                throw new IllegalStateException("source rejected the listener");
            }
            delegate.addListener(listener, executor);
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            return delegate.cancel(mayInterruptIfRunning);
        }

        @Override
        public boolean isCancelled() {
            return delegate.isCancelled();
        }

        @Override
        public boolean isDone() {
            return delegate.isDone();
        }

        @Override
        public @Nullable T get() throws InterruptedException, ExecutionException {
            return delegate.get();
        }

        @Override
        public @Nullable T get(long timeout, TimeUnit unit)
                throws InterruptedException, ExecutionException, TimeoutException {
            return delegate.get(timeout, unit);
        }

        boolean succeed(@Nullable T value) {
            return delegate.set(value);
        }

        boolean fail(Throwable failure) {
            return delegate.setException(failure);
        }

        List<Runnable> listeners() {
            return listeners;
        }
    }

    /**
     * A deadline scheduler that refuses every arming, standing in for the retired scheduler of a
     * runtime whose services already shut down while an admission was still binding.
     */
    private static final class RejectedDeadlineScheduler extends AbstractExecutorService
            implements ScheduledExecutorService {

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            throw rejection();
        }

        @Override
        public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit) {
            throw rejection();
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) {
            throw rejection();
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(
                Runnable command, long initialDelay, long delay, TimeUnit unit) {
            throw rejection();
        }

        @Override
        public void execute(Runnable command) {
            throw rejection();
        }

        private static RejectedExecutionException rejection() {
            return new RejectedExecutionException("deadline scheduler is shut down");
        }

        @Override
        public void shutdown() {}

        @Override
        public List<Runnable> shutdownNow() {
            return Collections.emptyList();
        }

        @Override
        public boolean isShutdown() {
            return true;
        }

        @Override
        public boolean isTerminated() {
            return true;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }
    }
}
