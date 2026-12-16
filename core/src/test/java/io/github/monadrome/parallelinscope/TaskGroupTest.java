package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TaskGroupTest {
    private static final TaskKey<String> KEY_TEXT_STRING = TaskKey.named("text");
    private static final TaskKey<Integer> KEY_NUMBER_INTEGER = TaskKey.named("number");
    private static final TaskKey<String> KEY_USER_STRING = TaskKey.named("user");
    private static final TaskKey<String> KEY_MEMBER_STRING = TaskKey.named("member");
    private static final TaskKey<Thread> KEY_INLINE_THREAD = TaskKey.named("inline");
    private static final TaskKey<Integer> KEY_FAILED_INTEGER = TaskKey.named("failed");
    private static final TaskKey<Integer> KEY_FINE_INTEGER = TaskKey.named("fine");
    private static final TaskKey<Integer> KEY_CANCELLED_INTEGER = TaskKey.named("cancelled");
    private static final TaskKey<Integer> KEY_FIRST_INTEGER = TaskKey.named("first");
    private static final TaskKey<Integer> KEY_SECOND_INTEGER = TaskKey.named("second");
    private static final TaskKey<Integer> KEY_ONE_INTEGER = TaskKey.named("one");
    private static final TaskKey<Integer> KEY_MEMBER_INTEGER = TaskKey.named("member");
    private static final TaskKey<Long> KEY_MEMBER_LONG = TaskKey.named("member");
    private static final TaskKey<long[]> KEY_MEMBER_LONG__ = TaskKey.named("member");
    private static final TaskKey<MultiTaskContext> KEY_CHILD_MULTITASKCONTEXT = TaskKey.named("child");

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    @Test
    void buildsAndSubmitsHeterogeneousMembersAtOneBoundary() throws Exception {
        ExecutorService first = Executors.newSingleThreadExecutor();
        ExecutorService second = Executors.newSingleThreadExecutor();
        ParRuntime global = ParRuntime.builder()
                .register(ParId.of("first"), first)
                .register(ParId.of("second"), second)
                .build();
        try {
            AtomicInteger executions = new AtomicInteger();
            TaskGroup<Void> group = global.groupDraft("page", TIMEOUT)
                    .par(KEY_TEXT_STRING, global.par(ParId.of("first")), () -> "value-" + executions.incrementAndGet())
                    .par(KEY_NUMBER_INTEGER, global.par(ParId.of("second")), () -> 40 + executions.incrementAndGet())
                    .submitAll();

            assertThat(group.futureOf(KEY_TEXT_STRING).get(2, TimeUnit.SECONDS)).startsWith("value-");
            assertThat(group.futureOf(KEY_NUMBER_INTEGER).get(2, TimeUnit.SECONDS))
                    .isBetween(41, 42);
            TaskGroupReport result = group.convergenceFuture().get(2, TimeUnit.SECONDS);

            assertThat(executions).hasValue(2);
            TerminationAssertions.assertScopeSucceeded(result.termination());
            assertThat(result.members().keySet()).containsExactly("text", "number");
            assertThat(group.members().keySet()).containsExactly("text", "number");
            assertThat(group.findMember("text")).contains(group.futureOf(KEY_TEXT_STRING));
            // Member handles are gone: a name declared by another group's chain is simply not a
            // member of this one, and both name lookups reject it the same way.
            String foreign = foreignMemberName();
            assertThatThrownBy(() -> group.futureOf(foreign)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> group.callableReleased(foreign)).isInstanceOf(IllegalArgumentException.class);
        } finally {
            global.close();
            first.shutdownNow();
            second.shutdownNow();
        }
    }

    /**
     * The name of a member declared by a group of an unrelated {@code ParRuntime}: lookup is
     * per-group, so a name that is real elsewhere is unknown to the group under test.
     */
    private static String foreignMemberName() {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime other =
                ParRuntime.builder().register(ParId.of("p"), executor).build();
        String name = "foreign";
        try (TaskGroup<Void> foreign = other.groupDraft("other", TIMEOUT)
                .par(TaskKey.<String>named(name), other.par(ParId.of("p")), () -> "value")
                .submitAll()) {
            assertThat(foreign.members().keySet()).containsExactly(name);
            return name;
        } finally {
            other.close();
            executor.shutdownNow();
        }
    }

    @Test
    void memberNameOwnsExecutionDiagnostics() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try {
            TaskGroup<Void> group = global.groupDraft("page", TIMEOUT)
                    .par(KEY_USER_STRING, global.par(ParId.of("worker")), () -> {
                        MultiTaskContext context = Objects.requireNonNull(TaskExecutionContext.current())
                                .multiTaskContext();
                        context.cancellationToken().cancel();
                        assertThat(context.name()).isEqualTo("user");
                        assertThatThrownBy(Checkpoints::checkpoint).isInstanceOf(CancellationException.class);
                        return "alice";
                    })
                    .submitAll();
            assertThat(group.futureOf(KEY_USER_STRING).get(2, TimeUnit.SECONDS)).isEqualTo("alice");
            TaskGroupReport result = group.convergenceFuture().get(2, TimeUnit.SECONDS);

            assertThat(group.futureOf(KEY_USER_STRING)
                            .completionFuture()
                            .get(2, TimeUnit.SECONDS)
                            .taskName())
                    .isEqualTo("user");
            assertThat(Objects.requireNonNull(result.members().get("user")).taskName())
                    .isEqualTo("user");
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void declarationRunsNothingAndTtlSnapshotIsTakenAtSubmit() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        TransmittableThreadLocal<String> ttl = new TransmittableThreadLocal<>();
        try {
            AtomicInteger calls = new AtomicInteger();
            ttl.set("configure");
            GroupDraft.Step declaration = global.groupDraft("ttl", TIMEOUT)
                    .par(KEY_MEMBER_STRING, global.par(ParId.of("worker")), () -> {
                        calls.incrementAndGet();
                        return ttl.get();
                    });

            assertThat(calls).hasValue(0);
            ttl.set("submit");
            TaskGroup<Void> group = declaration.submitAll();

            assertThat(group.futureOf(KEY_MEMBER_STRING).get(2, TimeUnit.SECONDS))
                    .isEqualTo("submit");
            assertThat(calls).hasValue(1);
        } finally {
            ttl.remove();
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void failureIsFailFastAndCancelsUnfinishedSibling() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        CountDownLatch running = new CountDownLatch(1);
        try {
            TaskGroupReport result = global.groupDraft("fail-fast", TIMEOUT)
                    .par(TaskKey.<Integer>named("slow"), global.par(ParId.of("worker")), () -> {
                        running.countDown();
                        Thread.sleep(10_000);
                        return 1;
                    })
                    .par(TaskKey.<Integer>named("failure"), global.par(ParId.of("worker")), () -> {
                        running.await(2, TimeUnit.SECONDS);
                        throw new IllegalStateException("boom");
                    })
                    .submitAll()
                    .convergenceFuture()
                    .get(2, TimeUnit.SECONDS);

            TerminationAssertions.assertScopeFailed(result.termination());
            assertThat(result.failedTaskName()).isEqualTo("failure");
            TerminationAssertions.assertUserFailure(
                    Objects.requireNonNull(result.members().get("failure")).termination());
            TerminationAssertions.assertCancelled(
                    Objects.requireNonNull(result.members().get("slow")).termination(),
                    CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    /**
     * The group outcome must not depend on completion order: a failure that completes last (so the
     * group token is still RUNNING when the group converges) reads the same user failure as one
     * that completes first.
     */
    @Test
    void failureCompletingLastIsStillReportedAsUserFailure() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try {
            TaskGroupReport result = global.groupDraft("late-failure", TIMEOUT)
                    .par(TaskKey.<Integer>named("fast"), global.par(ParId.of("worker")), () -> 1)
                    .par(TaskKey.<Integer>named("slow-boom"), global.par(ParId.of("worker")), () -> {
                        Thread.sleep(200);
                        throw new IllegalStateException("boom-late");
                    })
                    .submitAll()
                    .convergenceFuture()
                    .get(2, TimeUnit.SECONDS);

            TerminationAssertions.assertScopeFailed(result.termination());
            assertThat(result.failedTaskName()).isEqualTo("slow-boom");
            TerminationAssertions.assertSuccess(
                    Objects.requireNonNull(result.members().get("fast")).termination());
            TerminationAssertions.assertUserFailure(
                    Objects.requireNonNull(result.members().get("slow-boom")).termination());
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    /** A lone rejected member converges on a still-RUNNING group token; the recorded submission failure still wins. */
    @Test
    void loneSubmissionFailureIsReportedAsSubmissionFailure() throws Exception {
        ExecutorService rejecting = new RejectingExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("reject"), rejecting).build();
        try {
            TaskGroup<Void> group = global.groupDraft("lone-rejection", TIMEOUT)
                    .par(
                            TaskKey.<Integer>named("rejected"),
                            global.par(ParId.of("reject")),
                            TaskOptions.timeout(TIMEOUT),
                            () -> 1)
                    .submitAll();
            TaskGroupReport result = group.convergenceFuture().get(2, TimeUnit.SECONDS);

            TerminationAssertions.assertScopeFailed(result.termination());
            assertThat(result.failedTaskName()).isEqualTo("rejected");
            TerminationAssertions.assertSubmissionFailure(
                    Objects.requireNonNull(result.members().get("rejected")).termination());
            // The rejected execution never ran and its holder was released with the rejection.
            assertThat(group.callableReleased("rejected")).isTrue();
        } finally {
            global.close();
            rejecting.shutdownNow();
        }
    }

    /**
     * A member whose executor is a direct executor service runs on the thread that submitted the
     * group — the executor, declared at registration, decides.
     */
    @Test
    void memberRunsOnTheSubmittingThreadWhenTheExecutorIsDirect() throws Exception {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("direct"), direct).build();
        Thread submitter = Thread.currentThread();
        try {
            TaskGroup<Void> group = global.groupDraft("inline-member", TIMEOUT)
                    .par(
                            KEY_INLINE_THREAD,
                            global.par(ParId.of("direct")),
                            TaskOptions.timeout(Duration.ofSeconds(30)),
                            Thread::currentThread)
                    .submitAll();

            assertThat(group.futureOf(KEY_INLINE_THREAD).get(2, TimeUnit.SECONDS))
                    .isSameAs(submitter);
            TerminationAssertions.assertScopeSucceeded(
                    group.convergenceFuture().get(2, TimeUnit.SECONDS).termination());
        } finally {
            global.close();
            direct.shutdownNow();
        }
    }

    /**
     * The default for every member type: a rejected member fails without entering user code.
     */
    @Test
    void rejectedCpuMemberFailsWithoutRunningItsExecutionByDefault() throws Exception {
        ExecutorService rejecting = new RejectingExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("reject"), rejecting).build();
        AtomicReference<Boolean> executionRan = new AtomicReference<>(false);
        try {
            TaskGroupReport result = global.groupDraft("rejected-member", TIMEOUT)
                    .par(
                            TaskKey.<Integer>named("rejected"),
                            global.par(ParId.of("reject")),
                            TaskOptions.timeout(Duration.ofSeconds(30)),
                            () -> {
                                executionRan.set(true);
                                return 1;
                            })
                    .submitAll()
                    .convergenceFuture()
                    .get(2, TimeUnit.SECONDS);

            TerminationAssertions.assertScopeFailed(result.termination());
            TerminationAssertions.assertSubmissionFailure(
                    Objects.requireNonNull(result.members().get("rejected")).termination());
            assertThat(executionRan.get()).isFalse();
        } finally {
            global.close();
            rejecting.shutdownNow();
        }
    }

    /**
     * A member executor whose handoff throws an {@code Error} terminates the member as a submission
     * failure: {@code submitAll} still returns the group, the convergence barrier reaches its
     * count with every member terminal, and the completion future completes normally with the
     * group snapshot. The original {@code Error} stays reachable through the {@code
     * SubmissionException} cause.
     */
    @Test
    void memberHandoffErrorTerminatesMemberAndCompletesGroupNormally() throws Exception {
        ExecutorService broken = brokenAtHandoff();
        ExecutorService healthy = Executors.newSingleThreadExecutor();
        ParRuntime global = ParRuntime.builder()
                .register(ParId.of("broken"), broken)
                .register(ParId.of("healthy"), healthy)
                .build();
        try {
            TaskGroup<Void> group = global.groupDraft("handoff-error", TIMEOUT)
                    .par(KEY_FAILED_INTEGER, global.par(ParId.of("broken")), () -> 1)
                    .par(KEY_FINE_INTEGER, global.par(ParId.of("healthy")), () -> 2)
                    .submitAll();
            TaskGroupReport result = group.convergenceFuture().get(2, TimeUnit.SECONDS);

            TerminationAssertions.assertScopeFailed(result.termination());
            assertThat(result.failedTaskName()).isEqualTo("failed");
            TerminationAssertions.assertSubmissionFailure(
                    group.futureOf(KEY_FAILED_INTEGER).termination());
            assertThat(group.futureOf(KEY_FAILED_INTEGER).failure())
                    .isInstanceOf(SubmissionException.class)
                    .hasCauseInstanceOf(AssertionError.class);
            assertThat(group.callableReleased("failed")).isTrue();
            // Every member is terminal: the barrier counted the failure instead of waiting forever.
            assertThat(group.futureOf(KEY_FAILED_INTEGER).isDone()).isTrue();
            assertThat(group.futureOf(KEY_FINE_INTEGER).isDone()).isTrue();
            assertThat(result.members().keySet()).containsExactlyInAnyOrder("failed", "fine");
        } finally {
            global.close();
            broken.shutdownNow();
            healthy.shutdownNow();
        }
    }

    /**
     * R6: a user-installed logging handler that throws must not change the member's terminal path.
     * The handoff {@code Error}'s SEVERE diagnostic runs after the prepared future is rejected in
     * {@link ExecutionPhaseHintFuture#submitPrepared}; without isolation the logging failure would
     * escape {@code runAll()} with the wrong failure and skip the frozen result. Contract L7: any handoff {@code Throwable} must terminate the prepared future with
     * the original cause, and the group submission contract keeps post-admission submission failure
     * in the returned results rather than a synchronous throw. The clean handler is the control:
     * identical result path, and the SEVERE diagnostic is still published with the original {@code
     * Error} attached.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void memberHandoffErrorSurvivesABrokenLogHandler(boolean brokenHandler) throws Exception {
        ExecutorService broken = brokenAtHandoff();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("broken"), broken).build();
        Logger kernelLogger = Logger.getLogger(ExecutionPhaseHintFuture.class.getName());
        List<LogRecord> captured = Collections.synchronizedList(new ArrayList<>());
        Handler handler = boomOnHandoffError(brokenHandler, captured);
        kernelLogger.addHandler(handler);
        try {
            TaskGroupResult<Void> result = global.group("handoff-logging", TIMEOUT)
                    .par(KEY_FAILED_INTEGER, global.par(ParId.of("broken")), () -> 1)
                    .runAll();

            TerminationAssertions.assertScopeFailed(result.termination());
            assertThat(result.failedTaskName()).isEqualTo("failed");
            TerminationAssertions.assertSubmissionFailure(result.resultAt(0).termination());
            assertThat(result.resultAt(0).failure())
                    .isInstanceOf(SubmissionException.class)
                    .hasCauseInstanceOf(AssertionError.class);
            assertThat(result.terminationKindCounts()).containsEntry(TaskTermination.Kind.FAILED, 1);
            assertThat(global.inFlight()).isZero();
            assertThat(captured).anySatisfy(record -> {
                assertThat(record.getLevel()).isEqualTo(Level.SEVERE);
                assertThat(record.getThrown()).isInstanceOf(AssertionError.class);
                assertThat(record.getMessage()).contains("failed");
            });
        } finally {
            kernelLogger.removeHandler(handler);
            global.close();
            broken.shutdownNow();
        }
    }

    /**
     * Pre-admission validation stays synchronous even when a member executor is broken at handoff:
     * the failure that still reaches {@code submitAll} — an inherited deadline with no enclosing
     * scoped task — fails the submission directly, before any member submission, and nothing is
     * retained.
     */
    @Test
    void preAdmissionValidationThrowsSynchronouslyWithBrokenHandoffExecutor() {
        ExecutorService broken = brokenAtHandoff();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("broken"), broken).build();
        try {
            assertThatThrownBy(() -> global.groupDraftInheriting("pre-admission")
                            .par(KEY_MEMBER_INTEGER, global.par(ParId.of("broken")), () -> 1)
                            .submitAll())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("no enclosing deadline to inherit");
            assertThat(global.inFlight()).isZero();
        } finally {
            global.close();
            broken.shutdownNow();
        }
    }

    /**
     * A group deadline that already expired before submission commits TIMEOUT synchronously during
     * bind: members are cancelled before their submission loop runs, so no member enters user
     * code and the group reports TIMEOUT rather than SUCCESS.
     */
    @Test
    void expiredGroupDeadlineSkipsMemberSubmissionAndReportsTimeout() throws Exception {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), direct).build();
        try {
            AtomicInteger calls = new AtomicInteger();
            TaskGroupReport result = global.groupDraft("expired", Duration.ofNanos(1))
                    .par(KEY_MEMBER_INTEGER, global.par(ParId.of("worker")), calls::incrementAndGet)
                    .submitAll()
                    .convergenceFuture()
                    .get(2, TimeUnit.SECONDS);

            assertThat(calls).hasValue(0);
            TerminationAssertions.assertScopeCancelled(result.termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
            TerminationAssertions.assertCancelled(
                    Objects.requireNonNull(result.members().get("member")).termination(),
                    CancellationReason.Kind.DEADLINE_EXCEEDED);
        } finally {
            global.close();
            direct.shutdownNow();
        }
    }

    @Test
    void groupAndMemberDeadlinesConvergeAsTimeout() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try {
            TaskGroupReport first = global.groupDraft("group-timeout", Duration.ofMillis(30))
                    .par(
                            TaskKey.<Integer>named("slow"),
                            global.par(ParId.of("worker")),
                            TaskOptions.timeout(Duration.ofSeconds(2)),
                            () -> {
                                Thread.sleep(10_000);
                                return 1;
                            })
                    .submitAll()
                    .convergenceFuture()
                    .get(2, TimeUnit.SECONDS);
            TerminationAssertions.assertScopeCancelled(first.termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
            TerminationAssertions.assertCancelled(
                    Objects.requireNonNull(first.members().get("slow")).termination(),
                    CancellationReason.Kind.DEADLINE_EXCEEDED);

            TaskGroupReport second = global.groupDraft("member-timeout", TIMEOUT)
                    .par(
                            TaskKey.<Integer>named("slow"),
                            global.par(ParId.of("worker")),
                            TaskOptions.timeout(Duration.ofMillis(30)),
                            () -> {
                                Thread.sleep(10_000);
                                return 1;
                            })
                    .submitAll()
                    .convergenceFuture()
                    .get(2, TimeUnit.SECONDS);
            TerminationAssertions.assertScopeCancelled(second.termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
            TerminationAssertions.assertCancelled(
                    Objects.requireNonNull(second.members().get("slow")).termination(),
                    CancellationReason.Kind.DEADLINE_EXCEEDED);
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void directMemberCancellationCascadesToUnfinishedSibling() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        CountDownLatch release = new CountDownLatch(1);
        try {
            TaskGroup<Void> group = global.groupDraft("member-cancel", TIMEOUT)
                    .par(KEY_CANCELLED_INTEGER, global.par(ParId.of("worker")), () -> {
                        release.await();
                        return 1;
                    })
                    .par(TaskKey.<Integer>named("sibling"), global.par(ParId.of("worker")), () -> {
                        release.await(10, TimeUnit.SECONDS);
                        return 2;
                    })
                    .submitAll();
            group.futureOf(KEY_CANCELLED_INTEGER).cancel(true);

            TaskGroupReport result = group.convergenceFuture().get(2, TimeUnit.SECONDS);
            TerminationAssertions.assertScopeCancelled(
                    result.termination(), CancellationReason.Kind.CANCELLED_BY_MEMBER);
            TerminationAssertions.assertCancelled(
                    Objects.requireNonNull(result.members().get("cancelled")).termination(),
                    CancellationReason.Kind.CANCELLED_BY_CALLER);
            TerminationAssertions.assertCancelled(
                    Objects.requireNonNull(result.members().get("sibling")).termination(),
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        } finally {
            release.countDown();
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void memberTimeoutEscalatesToGroupTimeoutAndCancelsSibling() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try {
            TaskGroupReport result = global.groupDraft("member-timeout", TIMEOUT)
                    .par(
                            TaskKey.<Integer>named("slow"),
                            global.par(ParId.of("worker")),
                            TaskOptions.timeout(Duration.ofMillis(50)),
                            () -> {
                                Thread.sleep(10_000);
                                return 1;
                            })
                    .par(TaskKey.<Integer>named("sibling"), global.par(ParId.of("worker")), () -> {
                        Thread.sleep(10_000);
                        return 2;
                    })
                    .submitAll()
                    .convergenceFuture()
                    .get(2, TimeUnit.SECONDS);

            TerminationAssertions.assertScopeCancelled(result.termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
            TerminationAssertions.assertCancelled(
                    Objects.requireNonNull(result.members().get("slow")).termination(),
                    CancellationReason.Kind.DEADLINE_EXCEEDED);
            TerminationAssertions.assertCancelled(
                    Objects.requireNonNull(result.members().get("sibling")).termination(),
                    CancellationReason.Kind.DEADLINE_EXCEEDED);
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void mixedMemberDeadlinesAttributeBoundAndSkippedPathsCorrectly() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try {
            // "tight" binds its own stricter deadline; "shared" resolves to exactly the group
            // deadline and skips the member bind. Both paths must still attribute TIMEOUT.
            TaskGroupReport result = global.groupDraft("mixed-deadlines", TIMEOUT)
                    .par(
                            TaskKey.<Integer>named("tight"),
                            global.par(ParId.of("worker")),
                            TaskOptions.timeout(Duration.ofMillis(50)),
                            () -> {
                                Thread.sleep(10_000);
                                return 1;
                            })
                    .par(
                            TaskKey.<Integer>named("shared"),
                            global.par(ParId.of("worker")),
                            TaskOptions.timeout(TIMEOUT),
                            () -> {
                                Thread.sleep(10_000);
                                return 2;
                            })
                    .submitAll()
                    .convergenceFuture()
                    .get(2, TimeUnit.SECONDS);

            TerminationAssertions.assertScopeCancelled(result.termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
            TerminationAssertions.assertCancelled(
                    Objects.requireNonNull(result.members().get("tight")).termination(),
                    CancellationReason.Kind.DEADLINE_EXCEEDED);
            TerminationAssertions.assertCancelled(
                    Objects.requireNonNull(result.members().get("shared")).termination(),
                    CancellationReason.Kind.DEADLINE_EXCEEDED);
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void groupTimeoutPropagatesThroughSkippedMemberBindIntoNestedBatch() throws Exception {
        ExecutorService outer = Executors.newSingleThreadExecutor();
        ExecutorService inner = Executors.newSingleThreadExecutor();
        ParRuntime global = ParRuntime.builder()
                .register(ParId.of("outer"), outer)
                .register(ParId.of("inner"), inner)
                .build();
        AtomicReference<CancellationToken> memberToken = new AtomicReference<>();
        AtomicReference<CancellationToken> nestedToken = new AtomicReference<>();
        AtomicReference<ListenableFuture<?>> nestedFuture = new AtomicReference<>();
        CountDownLatch nestedRunning = new CountDownLatch(1);
        try {
            // The member inherits the group deadline, so its token is never bound; propagation to
            // the nested batch rides the token constructor listener chain alone.
            TaskGroup<Void> group = global.groupDraft("nested-propagation", Duration.ofMillis(50))
                    .par(KEY_MEMBER_INTEGER, global.par(ParId.of("outer")), () -> {
                        memberToken.set(Objects.requireNonNull(TaskExecutionContext.current())
                                .multiTaskContext()
                                .cancellationToken());
                        TaskBatch<Integer> nested = global.par(ParId.of("inner"))
                                .submitBatch(
                                        Arrays.asList(1),
                                        ignored -> {
                                            nestedToken.set(Objects.requireNonNull(TaskExecutionContext.current())
                                                    .multiTaskContext()
                                                    .cancellationToken());
                                            nestedRunning.countDown();
                                            try {
                                                new CountDownLatch(1).await(10, TimeUnit.SECONDS);
                                            } catch (InterruptedException interrupted) {
                                                Thread.currentThread().interrupt();
                                            }
                                            return 1;
                                        },
                                        BatchOptions.inheritTimeout("nested"));
                        nestedFuture.set(nested.results().get(0));
                        try {
                            return nested.results().get(0).get(10, TimeUnit.SECONDS);
                        } catch (Exception failure) {
                            throw new RuntimeException(failure);
                        }
                    })
                    .submitAll();
            assertThat(nestedRunning.await(2, TimeUnit.SECONDS)).isTrue();
            TaskGroupReport result = group.convergenceFuture().get(2, TimeUnit.SECONDS);

            // Two timers share the group deadline: the group token's own and the nested batch's
            // (both inherit the same instant). If the group timer wins, the group converges as
            // TIMEOUT; if the nested timer wins, the member surfaces the nested cancellation as a
            // failure while the group token is still RUNNING, and the group adopts the recorded
            // member failure as a user failure. Either way the deadline reached every level
            // (asserted below).
            assertThat(result.termination().kind()).isIn(ScopeTermination.Kind.CANCELLED, ScopeTermination.Kind.FAILED);
            // The member token is never bound, so only constructor-listener propagation from the
            // group token can move it; await the cascade, which runs after the group converges.
            Awaitility.await()
                    .atMost(2, TimeUnit.SECONDS)
                    .until(() -> Objects.requireNonNull(memberToken.get()).state()
                                    == CancellationToken.State.PROPAGATED_CANCELLED
                            && Objects.requireNonNull(nestedToken.get()).state() != CancellationToken.State.RUNNING
                            && Objects.requireNonNull(nestedFuture.get()).isCancelled());
            // The nested batch inherits the group deadline, so its own timer races the propagated
            // cancellation; either terminal state attests the deadline reached the nested batch.
            assertThat(Objects.requireNonNull(nestedToken.get()).state())
                    .isIn(CancellationToken.State.PROPAGATED_CANCELLED, CancellationToken.State.TIMEOUT);
        } finally {
            global.close();
            outer.shutdownNow();
            inner.shutdownNow();
        }
    }

    @Test
    void explicitGroupCancellationClassifiesEveryUnfinishedMember() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        CountDownLatch started = new CountDownLatch(2);
        try {
            TaskGroup<Void> group = global.groupDraft("cancel", TIMEOUT)
                    .par(TaskKey.<String>named("one"), global.par(ParId.of("worker")), () -> {
                        started.countDown();
                        Thread.sleep(10_000);
                        return "one";
                    })
                    .par(TaskKey.<String>named("two"), global.par(ParId.of("worker")), () -> {
                        started.countDown();
                        Thread.sleep(10_000);
                        return "two";
                    })
                    .submitAll();
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();

            group.cancel();
            group.cancel();
            TaskGroupReport result = group.convergenceFuture().get(2, TimeUnit.SECONDS);

            TerminationAssertions.assertScopeCancelled(
                    result.termination(), CancellationReason.Kind.CANCELLED_BY_CALLER);
            assertThat(result.members().values())
                    .allSatisfy(observed -> TerminationAssertions.assertCancelled(
                            observed.termination(), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE));
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void inlineMembersRunDuringSubmitOverACompleteFrozenRegistry() throws Exception {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("direct"), direct).build();
        try {
            Thread submitThread = Thread.currentThread();
            AtomicReference<Thread> firstThread = new AtomicReference<>();
            TaskGroup<Void> group = global.groupDraft("inline", TIMEOUT)
                    .par(KEY_FIRST_INTEGER, global.par(ParId.of("direct")), () -> {
                        firstThread.set(Thread.currentThread());
                        return 1;
                    })
                    .par(KEY_SECOND_INTEGER, global.par(ParId.of("direct")), () -> 2)
                    .submitAll();

            assertThat(firstThread.get()).isSameAs(submitThread);
            assertThat(group.members().keySet()).containsExactly("first", "second");
            assertThat(group.futureOf(KEY_FIRST_INTEGER).get()).isEqualTo(1);
            assertThat(group.futureOf(KEY_SECOND_INTEGER).get()).isEqualTo(2);
            TerminationAssertions.assertScopeSucceeded(
                    group.convergenceFuture().get().termination());
        } finally {
            global.close();
            direct.shutdownNow();
        }
    }

    @Test
    void rejectionIsSubmissionFailureAndLaterPreparedTaskNeverRuns() throws Exception {
        ExecutorService rejecting = new RejectingExecutor();
        ExecutorService normal = Executors.newSingleThreadExecutor();
        ParRuntime global = ParRuntime.builder()
                .register(ParId.of("reject"), rejecting)
                .register(ParId.of("normal"), normal)
                .build();
        AtomicInteger calls = new AtomicInteger();
        try {
            TaskGroupReport result = global.groupDraft("rejection", TIMEOUT)
                    .par(
                            TaskKey.<Integer>named("rejected"),
                            global.par(ParId.of("reject")),
                            TaskOptions.timeout(TIMEOUT),
                            () -> 1)
                    .par(TaskKey.<Integer>named("later"), global.par(ParId.of("normal")), calls::incrementAndGet)
                    .submitAll()
                    .convergenceFuture()
                    .get(2, TimeUnit.SECONDS);

            TerminationAssertions.assertScopeFailed(result.termination());
            TerminationAssertions.assertSubmissionFailure(
                    Objects.requireNonNull(result.members().get("rejected")).termination());
            TerminationAssertions.assertCancelled(
                    Objects.requireNonNull(result.members().get("later")).termination(),
                    CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
            assertThat(calls).hasValue(0);
            assertThat(SubmissionScope.current()).isNull();
        } finally {
            global.close();
            rejecting.shutdownNow();
            normal.shutdownNow();
        }
    }

    @Test
    void completionCallbackObservesTheResultOutsideCurrentTask() throws Exception {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        AtomicReference<TaskGroupReport> observed = new AtomicReference<>();
        AtomicReference<TaskExecutionContext> current = new AtomicReference<>();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("direct"), direct).build();
        try {
            // Group completion observation is the caller's own Guava callback registration; the
            // framework installs no listener and no current context.
            TaskGroup<Void> group = global.groupDraft("callback", TIMEOUT)
                    .par(KEY_ONE_INTEGER, global.par(ParId.of("direct")), () -> 1)
                    .submitAll();
            Futures.addCallback(
                    group.convergenceFuture(),
                    new FutureCallback<TaskGroupReport>() {
                        @Override
                        public void onSuccess(@Nullable TaskGroupReport result) {
                            observed.set(result);
                            current.set(TaskExecutionContext.current());
                        }

                        @Override
                        public void onFailure(Throwable failure) {}
                    },
                    MoreExecutors.directExecutor());

            TaskGroupReport result = group.convergenceFuture().get(2, TimeUnit.SECONDS);

            assertThat(observed.get()).isSameAs(result);
            assertThat(current.get()).isNull();
        } finally {
            global.close();
            direct.shutdownNow();
        }
    }

    @SuppressWarnings("NullAway")
    @Test
    void declarationValidatesItsMembersAndEachSubmitIsAFreshRun() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ExecutorService otherExecutor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        ParRuntime foreign =
                ParRuntime.builder().register(ParId.of("worker"), otherExecutor).build();
        try {
            GroupDraft.Start start = global.groupDraft("declaration", TIMEOUT);
            GroupDraft.Step step = start.par(KEY_ONE_INTEGER, global.par(ParId.of("worker")), () -> 1);
            assertThatThrownBy(() -> step.par(KEY_ONE_INTEGER, global.par(ParId.of("worker")), () -> 2))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> step.par(TaskKey.<Integer>named(" "), global.par(ParId.of("worker")), () -> 2))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> step.par(TaskKey.<Integer>named(null), global.par(ParId.of("worker")), () -> 2))
                    .isInstanceOf(NullPointerException.class);
            assertThatThrownBy(() -> step.par(TaskKey.<Integer>named("two"), null, () -> 2))
                    .isInstanceOf(NullPointerException.class);
            // A Par of another ParRuntime is rejected at declaration time, before any run state.
            assertThatThrownBy(() -> step.par(TaskKey.<Integer>named("two"), foreign.par(ParId.of("worker")), () -> 2))
                    .isInstanceOf(IllegalArgumentException.class);

            TaskGroup<Void> first = step.submitAll();
            // One-shot: the consumed chain cannot be extended or submitted again, and a saved
            // earlier stage is not a second draft.
            assertThatThrownBy(() -> step.par(TaskKey.<Integer>named("late"), global.par(ParId.of("worker")), () -> 3))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(step::submitAll).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> start.par(TaskKey.<Integer>named("late"), global.par(ParId.of("worker")), () -> 3))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(start::submitAll).isInstanceOf(IllegalStateException.class);
            assertThat(first.members().keySet()).containsExactly("one");

            // Every run declares its own members: the same shape submitted twice yields two
            // distinct groups with distinct futures.
            TaskGroup<Void> second = global.groupDraft("declaration", TIMEOUT)
                    .par(KEY_ONE_INTEGER, global.par(ParId.of("worker")), () -> 2)
                    .submitAll();
            assertThat(first.groupId()).isNotEqualTo(second.groupId());
            assertThat(first.futureOf(KEY_ONE_INTEGER)).isNotSameAs(second.futureOf(KEY_ONE_INTEGER));
            TerminationAssertions.assertScopeSucceeded(
                    first.convergenceFuture().get(2, TimeUnit.SECONDS).termination());
            TerminationAssertions.assertScopeSucceeded(
                    second.convergenceFuture().get(2, TimeUnit.SECONDS).termination());
            assertThat(second.futureOf(KEY_ONE_INTEGER).get(2, TimeUnit.SECONDS))
                    .isEqualTo(2);
        } finally {
            global.close();
            foreign.close();
            executor.shutdownNow();
            otherExecutor.shutdownNow();
        }
    }

    @Test
    void memberNamesResolveWithinTheirOwnGroup() throws Exception {
        ParRuntime global = ParRuntime.builder()
                .register(ParId.of("p"), Executors.newSingleThreadExecutor())
                .build();
        try {
            TaskGroup<Void> first = global.groupDraft("first", TIMEOUT)
                    .par(KEY_USER_STRING, global.par(ParId.of("p")), () -> "first-user")
                    .submitAll();
            TaskGroup<Void> second = global.groupDraft("second", TIMEOUT)
                    .par(KEY_USER_STRING, global.par(ParId.of("p")), () -> "second-user")
                    .submitAll();

            // Name lookup is group-local: a same-named member of another group is a different
            // member, so neither group's future resolves the other's.
            assertThat(first.futureOf(KEY_USER_STRING)).isNotSameAs(second.futureOf(KEY_USER_STRING));
            assertThat(first.futureOf(KEY_USER_STRING).get(2, TimeUnit.SECONDS)).isEqualTo("first-user");
            assertThat(second.futureOf(KEY_USER_STRING).get(2, TimeUnit.SECONDS))
                    .isEqualTo("second-user");
            assertThat(first.groupId()).isNotEqualTo(second.groupId());
        } finally {
            global.close();
        }
    }

    @SuppressWarnings("NullAway")
    @Test
    void futureRejectsAnUnknownMemberName() throws Exception {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("direct"), direct).build();
        try {
            TaskGroup<Void> group = global.groupDraft("typed", TIMEOUT)
                    .par(KEY_MEMBER_INTEGER, global.par(ParId.of("direct")), () -> 1)
                    .submitAll();

            assertThat(group.futureOf(KEY_MEMBER_INTEGER).get(2, TimeUnit.SECONDS))
                    .isEqualTo(1);
            // No handle can be foreign any more: an undeclared name is the only foreign lookup, and
            // the rejection message carries it.
            assertThatThrownBy(() -> group.futureOf("other"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("other");
            assertThatThrownBy(() -> group.futureOf((String) null)).isInstanceOf(NullPointerException.class);
        } finally {
            global.close();
            direct.shutdownNow();
        }
    }

    @Test
    void anEmptyNestedGroupInheritsTheDeadlineWithoutKeepingACancellationLink() throws Exception {
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        try (ParRuntime global =
                ParRuntime.builder().register(ParId.of("direct"), executor).build()) {
            TaskExecutionContext parent = PreparedStates.singleTaskContext("parent");
            TaskGroup<Void> group = TaskSubmissions.wrapScoped(
                            parent, () -> global.groupDraft("empty", TIMEOUT).submitAll())
                    .call();
            Task<TaskGroupReport> completed = (Task<TaskGroupReport>) group.convergenceFuture();
            TerminationAssertions.assertScopeSucceeded(
                    Objects.requireNonNull(completed.get(2, TimeUnit.SECONDS)).termination());
            assertThat(completed.deadlineNanos())
                    .isEqualTo(parent.multiTaskContext().cancellationToken().deadlineNanos());

            // A queued continuation shares the group's token. Cancelling it must stay caller-attributed.
            List<Runnable> queued = new ArrayList<>();
            Task<String> continuation = completed.transform(TaskGroupReport::groupName, queued::add);
            assertThat(queued).hasSize(1);
            parent.multiTaskContext().cancellationToken().cancel();
            assertThat(continuation.cancel(false)).isTrue();
            TerminationAssertions.assertCancelled(
                    Objects.requireNonNull(continuation.termination()), CancellationReason.Kind.CANCELLED_BY_CALLER);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void emptyGroupCompletesImmediatelyAndSubmitAfterCloseIsRejected() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try {
            TaskGroup<Void> group = global.groupDraft("empty", TIMEOUT).submitAll();
            TerminationAssertions.assertScopeSucceeded(
                    group.convergenceFuture().get().termination());

            global.close();
            assertThatThrownBy(() -> global.groupDraft("closed", TIMEOUT).submitAll())
                    .isInstanceOf(IllegalStateException.class);
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void memberWithInheritedTimeoutResolvesToTheGroupDeadline() throws Exception {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("direct"), direct).build();
        try {
            TaskGroup<Void> group = global.groupDraft("inherit-member", TIMEOUT)
                    .par(
                            KEY_MEMBER_LONG,
                            global.par(ParId.of("direct")),
                            () -> Objects.requireNonNull(TaskExecutionContext.current())
                                    .multiTaskContext()
                                    .deadlineNanos())
                    .submitAll();
            TaskGroupReport result = group.convergenceFuture().get(2, TimeUnit.SECONDS);

            assertThat(group.futureOf(KEY_MEMBER_LONG).get(2, TimeUnit.SECONDS)).isEqualTo(result.deadlineNanos());
        } finally {
            global.close();
            direct.shutdownNow();
        }
    }

    @Test
    void omittedMemberOptionsDefaultToAnInheritedTimeoutAndTheStandardPolicy() {
        // The par overload that omits options declares TaskOptions.inheritTimeout(), so those are
        // the member's options: no budget of its own and the standard policy. No accessor exposes
        // the declared options any more, so the defaults are pinned at their source; the runtime
        // consequence of the inherited timeout is asserted by
        // memberWithInheritedTimeoutResolvesToTheGroupDeadline.
        TaskOptions options = TaskOptions.inheritTimeout();

        assertThat(options.timeout()).isEmpty();
        assertThat(options.rejectEnqueue()).isFalse();
    }

    @Test
    void omittedMemberTimeoutIsStillCappedByTheGroupDeadline() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(1);
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try {
            TaskGroupReport result = global.groupDraft("capped-member", Duration.ofMillis(30))
                    .par(TaskKey.<Long>named("slow"), global.par(ParId.of("worker")), () -> {
                        Thread.sleep(10_000);
                        return 1L;
                    })
                    .submitAll()
                    .convergenceFuture()
                    .get(2, TimeUnit.SECONDS);

            TerminationAssertions.assertScopeCancelled(result.termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
            TerminationAssertions.assertCancelled(
                    Objects.requireNonNull(result.members().get("slow")).termination(),
                    CancellationReason.Kind.DEADLINE_EXCEEDED);
            assertThat(Objects.requireNonNull(result.members().get("slow")).startTimeNanos())
                    .isPositive();
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void memberWithTighterExplicitTimeoutKeepsItsOwnDeadline() throws Exception {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("direct"), direct).build();
        try {
            TaskGroup<Void> group = global.groupDraft("tight-member", TIMEOUT)
                    .par(
                            KEY_MEMBER_LONG,
                            global.par(ParId.of("direct")),
                            TaskOptions.timeout(Duration.ofMillis(100)),
                            () -> Objects.requireNonNull(TaskExecutionContext.current())
                                    .multiTaskContext()
                                    .deadlineNanos())
                    .submitAll();
            TaskGroupReport result = group.convergenceFuture().get(2, TimeUnit.SECONDS);

            assertThat(group.futureOf(KEY_MEMBER_LONG).get(2, TimeUnit.SECONDS)).isLessThan(result.deadlineNanos());
        } finally {
            global.close();
            direct.shutdownNow();
        }
    }

    @Test
    void nestedBatchInsideAMemberWithInheritedTimeoutUsesTheMemberDeadline() throws Exception {
        ExecutorService outer = Executors.newSingleThreadExecutor();
        ExecutorService inner = Executors.newSingleThreadExecutor();
        ParRuntime global = ParRuntime.builder()
                .register(ParId.of("outer"), outer)
                .register(ParId.of("inner"), inner)
                .build();
        try {
            TaskGroup<Void> group = global.groupDraft("nested-batch", TIMEOUT)
                    .par(KEY_MEMBER_LONG__, global.par(ParId.of("outer")), () -> {
                        long memberDeadline = Objects.requireNonNull(TaskExecutionContext.current())
                                .multiTaskContext()
                                .deadlineNanos();
                        TaskBatch<Long> nested = global.par(ParId.of("inner"))
                                .submitBatch(
                                        Arrays.asList(1),
                                        ignored -> Objects.requireNonNull(TaskExecutionContext.current())
                                                .multiTaskContext()
                                                .deadlineNanos(),
                                        BatchOptions.inheritTimeout("nested"));
                        try {
                            return new long[] {
                                memberDeadline, nested.results().get(0).get(2, TimeUnit.SECONDS)
                            };
                        } catch (Exception failure) {
                            throw new RuntimeException(failure);
                        }
                    })
                    .submitAll();
            long[] deadlines = group.futureOf(KEY_MEMBER_LONG__).get(2, TimeUnit.SECONDS);

            assertThat(deadlines[1]).isEqualTo(deadlines[0]);
            assertThat(deadlines[0])
                    .isEqualTo(
                            group.convergenceFuture().get(2, TimeUnit.SECONDS).deadlineNanos());
        } finally {
            global.close();
            outer.shutdownNow();
            inner.shutdownNow();
        }
    }

    @Test
    void inheritedGroupRequiresAnEnclosingScopedTask() throws Exception {
        ExecutorService outer = Executors.newSingleThreadExecutor();
        ExecutorService inner = Executors.newSingleThreadExecutor();
        ParRuntime global = ParRuntime.builder()
                .register(ParId.of("outer"), outer)
                .register(ParId.of("inner"), inner)
                .build();
        try {
            assertThatThrownBy(() -> global.groupDraftInheriting("orphan").submitAll())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("no enclosing deadline to inherit");
            // Run preparation failed before any admission completed: nothing is retained.
            assertThat(global.inFlight()).isZero();

            TaskBatch<Long> batch = global.par(ParId.of("outer"))
                    .submitBatch(
                            Arrays.asList(1),
                            ignored -> {
                                long outerDeadline = Objects.requireNonNull(TaskExecutionContext.current())
                                        .multiTaskContext()
                                        .deadlineNanos();
                                try {
                                    TaskGroupReport result = global.groupDraftInheriting("nested-group")
                                            .par(
                                                    TaskKey.<Integer>named("child"),
                                                    global.par(ParId.of("inner")),
                                                    () -> 1)
                                            .submitAll()
                                            .convergenceFuture()
                                            .get(2, TimeUnit.SECONDS);
                                    assertThat(result.deadlineNanos()).isEqualTo(outerDeadline);
                                    return result.deadlineNanos();
                                } catch (Exception failure) {
                                    throw new RuntimeException(failure);
                                }
                            },
                            BatchOptions.timeout("outer", TIMEOUT));

            assertThat(batch.results().get(0).get(2, TimeUnit.SECONDS)).isNotNull();
        } finally {
            global.close();
            outer.shutdownNow();
            inner.shutdownNow();
        }
    }

    @Test
    void nestedGroupCapturesOuterTaskAsStructuralParent() throws Exception {
        ExecutorService outer = Executors.newSingleThreadExecutor();
        ExecutorService inner = Executors.newSingleThreadExecutor();
        ParRuntime global = ParRuntime.builder()
                .register(ParId.of("outer"), outer)
                .register(ParId.of("inner"), inner)
                .build();
        try {
            TaskBatch<MultiTaskContext> result = global.par(ParId.of("outer"))
                    .submitBatch(
                            Arrays.asList(1),
                            ignored -> {
                                MultiTaskContext expectedParent = Objects.requireNonNull(TaskExecutionContext.current())
                                        .multiTaskContext();
                                TaskGroup<Void> group = global.groupDraft("nested", TIMEOUT)
                                        .par(
                                                KEY_CHILD_MULTITASKCONTEXT,
                                                global.par(ParId.of("inner")),
                                                () -> Objects.requireNonNull(TaskExecutionContext.current())
                                                        .multiTaskContext()
                                                        .structuralParent())
                                        .submitAll();
                                try {
                                    assertThat(group.futureOf(KEY_CHILD_MULTITASKCONTEXT)
                                                    .get(2, TimeUnit.SECONDS))
                                            .isSameAs(expectedParent);
                                    return expectedParent;
                                } catch (Exception failure) {
                                    throw new RuntimeException(failure);
                                }
                            },
                            BatchOptions.timeout("outer", TIMEOUT));
            assertThat(result.results().get(0).get(2, TimeUnit.SECONDS)).isNotNull();
        } finally {
            global.close();
            outer.shutdownNow();
            inner.shutdownNow();
        }
    }

    @Test
    void ancestorTimeoutPropagatesAsTimeoutIntoNestedGroup() throws Exception {
        ExecutorService outer = Executors.newSingleThreadExecutor();
        ExecutorService inner = Executors.newSingleThreadExecutor();
        ParRuntime global = ParRuntime.builder()
                .register(ParId.of("outer"), outer)
                .register(ParId.of("inner"), inner)
                .build();
        AtomicReference<TaskGroup<Void>> nestedGroup = new AtomicReference<>();
        try {
            TaskBatch<Object> result = global.par(ParId.of("outer"))
                    .submitBatch(
                            Arrays.asList(1),
                            ignored -> {
                                nestedGroup.set(global.groupDraft("nested", TIMEOUT)
                                        .par(TaskKey.<Integer>named("child"), global.par(ParId.of("inner")), () -> {
                                            Thread.sleep(10_000);
                                            return 1;
                                        })
                                        .submitAll());
                                try {
                                    new CountDownLatch(1).await(10, TimeUnit.SECONDS);
                                } catch (InterruptedException interrupted) {
                                    Thread.currentThread().interrupt();
                                }
                                return null;
                            },
                            BatchOptions.timeout("outer", Duration.ofMillis(50)));

            // The outer batch deadline cancels the outer task and propagates into the nested
            // group's token tree; the group keeps the originating timeout reason.
            Awaitility.await()
                    .atMost(2, TimeUnit.SECONDS)
                    .until(() -> Objects.requireNonNull(nestedGroup.get()) != null);
            TaskGroupReport nested = Objects.requireNonNull(nestedGroup.get())
                    .convergenceFuture()
                    .get(2, TimeUnit.SECONDS);

            assertThat(result.results().get(0)).isCancelled();
            TerminationAssertions.assertScopeCancelled(nested.termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
            TerminationAssertions.assertCancelled(
                    Objects.requireNonNull(nested.members().get("child")).termination(),
                    CancellationReason.Kind.DEADLINE_EXCEEDED);
        } finally {
            global.close();
            outer.shutdownNow();
            inner.shutdownNow();
        }
    }

    @Test
    void groupIdentifiersExposeConfiguredAndGeneratedValues() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try {
            TaskGroup<Void> group = global.groupDraft("named", TIMEOUT).submitAll();
            TaskGroupReport result = group.convergenceFuture().get(2, TimeUnit.SECONDS);

            assertThat(group.groupName()).isEqualTo("named");
            assertThat(result.groupName()).isEqualTo("named");
            assertThat(group.groupId()).isNotNull();
            assertThat(result.groupId()).isEqualTo(group.groupId());
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void closeAfterCompletionIsNoopAndCloseCancelsUnfinishedMembers() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        CountDownLatch started = new CountDownLatch(1);
        try {
            TaskGroup<Void> completed = global.groupDraft("done", TIMEOUT).submitAll();
            completed.convergenceFuture().get(2, TimeUnit.SECONDS);
            completed.close(); // must not disturb the recorded result
            TerminationAssertions.assertScopeSucceeded(
                    completed.convergenceFuture().get().termination());

            TaskGroup<Void> unfinished = global.groupDraft("close-cancel", TIMEOUT)
                    .par(TaskKey.<Integer>named("slow"), global.par(ParId.of("worker")), () -> {
                        started.countDown();
                        Thread.sleep(10_000);
                        return 1;
                    })
                    .submitAll();
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            unfinished.close();
            TaskGroupReport result = unfinished.convergenceFuture().get(2, TimeUnit.SECONDS);
            TerminationAssertions.assertScopeCancelled(
                    result.termination(), CancellationReason.Kind.CANCELLED_BY_CALLER);
            TerminationAssertions.assertCancelled(
                    Objects.requireNonNull(result.members().get("slow")).termination(),
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void outerBatchCancellationPropagatesIntoGroupAsGroupCancellation() throws Exception {
        ExecutorService outer = Executors.newSingleThreadExecutor();
        ExecutorService inner = Executors.newSingleThreadExecutor();
        ParRuntime global = ParRuntime.builder()
                .register(ParId.of("outer"), outer)
                .register(ParId.of("inner"), inner)
                .build();
        try {
            AtomicReference<CancellationToken> outerToken = new AtomicReference<>();
            AtomicReference<TaskGroup<Void>> publishedGroup = new AtomicReference<>();
            AtomicReference<String> observedReason = new AtomicReference<>();
            CountDownLatch groupBuilt = new CountDownLatch(1);
            TaskBatch<String> outerBatch = global.par(ParId.of("outer"))
                    .submitBatch(
                            Arrays.asList("x"),
                            ignored -> {
                                outerToken.set(Objects.requireNonNull(TaskExecutionContext.current())
                                        .multiTaskContext()
                                        .cancellationToken());
                                TaskGroup<Void> group = global.groupDraft("outer-cancel", TIMEOUT)
                                        .par(TaskKey.<Integer>named("slow"), global.par(ParId.of("inner")), () -> {
                                            Thread.sleep(10_000);
                                            return 1;
                                        })
                                        .submitAll();
                                publishedGroup.set(group);
                                groupBuilt.countDown();
                                // Stay inside the outer task until the group converges, so the
                                // outer batch token is still RUNNING when the test cancels it.
                                while (true) {
                                    try {
                                        String reason = com.google.common.base.Verify.verifyNotNull(
                                                        group.convergenceFuture()
                                                                .get()
                                                                .termination()
                                                                .cancellationReason())
                                                .kind()
                                                .name();
                                        // Record what the running task observed instead of
                                        // asserting on the outer future: the cancel cascade
                                        // hard-cancels bound futures right after the group
                                        // converges, so the task's return value races the
                                        // cancellation and is not a stable signal.
                                        observedReason.set(reason);
                                        return reason;
                                    } catch (InterruptedException interrupted) {
                                        // cancellation reached this task before the group settled;
                                        // keep waiting for the group's terminal reason
                                    } catch (ExecutionException failure) {
                                        throw new RuntimeException(failure);
                                    }
                                }
                            },
                            BatchOptions.timeout("outer", TIMEOUT));
            assertThat(groupBuilt.await(2, TimeUnit.SECONDS)).isTrue();
            Objects.requireNonNull(outerToken.get()).cancel();
            TaskGroup<Void> group = Objects.requireNonNull(publishedGroup.get());

            TaskGroupReport result = group.convergenceFuture().get(2, TimeUnit.SECONDS);
            TerminationAssertions.assertScopeCancelled(
                    result.termination(), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
            TerminationAssertions.assertCancelled(
                    Objects.requireNonNull(result.members().get("slow")).termination(),
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
            Awaitility.await()
                    .atMost(2, TimeUnit.SECONDS)
                    .until(() -> observedReason.get() != null
                            && outerBatch.results().get(0).isDone());
            assertThat(observedReason.get()).isEqualTo("CANCELLED_BY_PARENT_SCOPE");
        } finally {
            global.close();
            outer.shutdownNow();
            inner.shutdownNow();
        }
    }

    @Test
    void groupAdmittedBeforeOwnerCloseStillConverges() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            TaskGroup<Void> group = global.groupDraft("admitted", TIMEOUT)
                    .par(TaskKey.<Integer>named("slow"), global.par(ParId.of("worker")), () -> {
                        entered.countDown();
                        release.await(10, TimeUnit.SECONDS);
                        return 1;
                    })
                    .submitAll();
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            global.close();
            release.countDown();
            TerminationAssertions.assertScopeSucceeded(
                    group.convergenceFuture().get(2, TimeUnit.SECONDS).termination());
        } finally {
            release.countDown();
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void groupResultOrThrowRethrowsTheRecordedFailure() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try {
            IllegalStateException boom = new IllegalStateException("boom");
            TaskGroupReport result = global.groupDraft("page", TIMEOUT)
                    .par(KEY_TEXT_STRING, global.par(ParId.of("worker")), () -> {
                        throw boom;
                    })
                    .submitAll()
                    .convergenceFuture()
                    .get(2, TimeUnit.SECONDS);

            TerminationAssertions.assertScopeFailed(result.termination());
            assertThatThrownBy(result::orThrow).isSameAs(boom);
            assertThat(result.reportString()).contains("termination=FAILED", "failedTask=text");
            assertThat(result.terminationKindCounts()).containsEntry(TaskTermination.Kind.FAILED, 1);
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void groupResultOrThrowReturnsThisOnSuccessAndThrowsCancellationOtherwise() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try {
            TaskGroupReport success = global.groupDraft("ok-page", TIMEOUT)
                    .par(KEY_TEXT_STRING, global.par(ParId.of("worker")), () -> "value")
                    .submitAll()
                    .convergenceFuture()
                    .get(2, TimeUnit.SECONDS);
            assertThat(success.orThrow()).isSameAs(success);
            assertThat(success.reportString()).contains("SUCCESS:1", "termination=SUCCESS");

            TaskGroupReport cancelled = global.groupDraft("cancelled-page", TIMEOUT)
                    .par(KEY_TEXT_STRING, global.par(ParId.of("worker")), () -> {
                        Objects.requireNonNull(TaskExecutionContext.current())
                                .multiTaskContext()
                                .cancellationToken()
                                .cancel();
                        Checkpoints.checkpoint();
                        return "unreached";
                    })
                    .submitAll()
                    .convergenceFuture()
                    .get(2, TimeUnit.SECONDS);
            assertThatThrownBy(cancelled::orThrow).isInstanceOf(CancellationException.class);
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    static final class RejectingExecutor extends AbstractExecutorService {
        private volatile boolean shutdown;

        @Override
        public void shutdown() {
            shutdown = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown = true;
            return Collections.emptyList();
        }

        @Override
        public boolean isShutdown() {
            return shutdown;
        }

        @Override
        public boolean isTerminated() {
            return shutdown;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return shutdown;
        }

        @Override
        public void execute(Runnable command) {
            throw new RejectedExecutionException("rejected");
        }
    }

    /** An executor service whose handoff throws an {@code AssertionError} from {@code execute()}. */
    private static ExecutorService brokenAtHandoff() {
        return new AbstractExecutorService() {
            private volatile boolean shutdown;

            @Override
            public void shutdown() {
                shutdown = true;
            }

            @Override
            public List<Runnable> shutdownNow() {
                shutdown = true;
                return Collections.emptyList();
            }

            @Override
            public boolean isShutdown() {
                return shutdown;
            }

            @Override
            public boolean isTerminated() {
                return shutdown;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return shutdown;
            }

            @Override
            public void execute(Runnable command) {
                throw new AssertionError("handoff broken");
            }
        };
    }

    /**
     * Models the R6 fault: capture every record, and when asked to break, throw from {@code
     * publish} exactly on the SEVERE handoff-Error diagnostic. Other records pass through so
     * unrelated logging cannot disturb the test.
     */
    private static Handler boomOnHandoffError(boolean broken, List<LogRecord> captured) {
        return new Handler() {
            @Override
            public void publish(LogRecord record) {
                captured.add(record);
                if (broken
                        && record.getMessage() != null
                        && record.getMessage().contains("executor handoff threw an Error")) {
                    throw new IllegalStateException("handler boom");
                }
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
    }
}
