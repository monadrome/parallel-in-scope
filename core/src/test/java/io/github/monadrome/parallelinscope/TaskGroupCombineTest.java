package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class TaskGroupCombineTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    /** The declared combine's future: an empty terminalFuture() means no combine was declared. */
    private static <R> TaskFuture<R> declaredTerminal(TaskGroup<R> group) {
        return group.terminalFuture().orElseThrow(() -> new AssertionError("the group declared no combine"));
    }

    @Test
    void combineRunsOnceOnItsOwnExecutorAfterAllMembersSucceed() throws Exception {
        ExecutorService io = Executors.newFixedThreadPool(2);
        ExecutorService cpu = Executors.newSingleThreadExecutor();
        ParRuntime global = ParRuntime.builder()
                .register(ParId.of("io"), io)
                .register(ParId.of("cpu"), cpu)
                .build();
        try {
            AtomicInteger combineRuns = new AtomicInteger();
            AtomicReference<String> combineThread = new AtomicReference<>();
            AtomicReference<String> combineTask = new AtomicReference<>();
            TaskKey<String> user = TaskKey.named("user");
            TaskKey<List<String>> orders = TaskKey.named("orders");
            TaskGroup<String> group = global.groupDraft("page", TIMEOUT)
                    .par(user, global.par(ParId.of("io")), () -> "alice")
                    .par(orders, global.par(ParId.of("io")), () -> Collections.singletonList("order-1"))
                    .combine(TaskKey.<String>named("assemble"), global.par(ParId.of("cpu")), values -> {
                        combineRuns.incrementAndGet();
                        combineThread.set(Thread.currentThread().getName());
                        combineTask.set(Objects.requireNonNull(TaskExecutionContext.current())
                                .multiTaskContext()
                                .name());
                        return values.valueOf(user) + ":"
                                + Objects.requireNonNull(values.valueOf(orders)).get(0);
                    })
                    .submitAll();

            assertThat(declaredTerminal(group).get(2, TimeUnit.SECONDS)).isEqualTo("alice:order-1");
            TaskGroupReport result = group.convergenceFuture().get(2, TimeUnit.SECONDS);
            assertThat(combineRuns).hasValue(1);
            assertThat(combineThread.get()).isNotEqualTo(Thread.currentThread().getName());
            assertThat(combineTask.get()).isEqualTo("assemble");
            TerminationAssertions.assertScopeSucceeded(result.termination());
            assertThat(result.members().keySet()).containsExactly("user", "orders");
            assertThat(result.terminal()).isNotNull();
            assertThat(Objects.requireNonNull(result.terminal()).taskName()).isEqualTo("assemble");
            TerminationAssertions.assertSuccess(
                    Objects.requireNonNull(result.terminal()).termination());
            assertThat(result.failedTaskName()).isNull();
        } finally {
            global.close();
            io.shutdownNow();
            cpu.shutdownNow();
        }
    }

    @Test
    void memberFailureSkipsCombineAndTerminatesTerminalFuture() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try {
            AtomicInteger combineRuns = new AtomicInteger();
            TaskGroup<String> group = global.groupDraft("page", TIMEOUT)
                    .par(TaskKey.<String>named("failure"), global.par(ParId.of("worker")), () -> {
                        throw new IllegalStateException("boom");
                    })
                    .combineValues(TaskKey.<String>named("assemble"), global.par(ParId.of("worker")), values -> {
                        combineRuns.incrementAndGet();
                        return "unreachable";
                    })
                    .submitAll();
            TaskGroupReport result = group.convergenceFuture().get(2, TimeUnit.SECONDS);

            assertThat(combineRuns).hasValue(0);
            // Even a skipped combine counts toward convergence. Its future must settle.
            assertThat(declaredTerminal(group).isCancelled()).isTrue();
            TerminationAssertions.assertScopeFailed(result.termination());
            assertThat(result.failedTaskName()).isEqualTo("failure");
            TerminationAssertions.assertCancelled(
                    Objects.requireNonNull(result.terminal()).termination(),
                    CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
            assertThat(Objects.requireNonNull(result.terminal()).startTimeNanos())
                    .isZero();
            // No runner will release the skipped combine's callable, so cancellation must do it.
            assertThat(group.callableReleased("assemble")).isTrue();
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void combineFailureIsAttributedToTheCombineNotAMember() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try {
            TaskGroup<String> group = global.groupDraft("page", TIMEOUT)
                    .par(TaskKey.<String>named("user"), global.par(ParId.of("worker")), () -> "alice")
                    .combineValues(TaskKey.<String>named("assemble"), global.par(ParId.of("worker")), values -> {
                        throw new IOException("assemble failed");
                    })
                    .submitAll();
            TaskGroupReport result = group.convergenceFuture().get(2, TimeUnit.SECONDS);

            TerminationAssertions.assertScopeFailed(result.termination());
            assertThat(result.failedTaskName()).isEqualTo("assemble");
            TerminationAssertions.assertSuccess(
                    Objects.requireNonNull(result.members().get("user")).termination());
            TerminationAssertions.assertUserFailure(
                    Objects.requireNonNull(result.terminal()).termination());
            assertThat(Objects.requireNonNull(result.terminal()).failure()).isInstanceOf(IOException.class);
            assertThatThrownBy(() -> declaredTerminal(group).get())
                    .isInstanceOf(ExecutionException.class)
                    .cause()
                    .isInstanceOf(IOException.class);
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void rejectedCombineFailsAsSubmissionFailureWithoutInlineExecution() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ExecutorService rejecting = alwaysRejectingExecutor();
        ParRuntime global = ParRuntime.builder()
                .register(ParId.of("worker"), executor)
                .register(ParId.of("rejecting"), rejecting)
                .build();
        try {
            AtomicInteger combineRuns = new AtomicInteger();
            TaskGroupReport result = global.groupDraft("page", TIMEOUT)
                    .par(TaskKey.<String>named("user"), global.par(ParId.of("worker")), () -> "alice")
                    .combineValues(TaskKey.<String>named("assemble"), global.par(ParId.of("rejecting")), values -> {
                        combineRuns.incrementAndGet();
                        return "unreachable";
                    })
                    .submitAll()
                    .convergenceFuture()
                    .get(2, TimeUnit.SECONDS);

            assertThat(combineRuns).hasValue(0);
            TerminationAssertions.assertScopeFailed(result.termination());
            assertThat(result.failedTaskName()).isEqualTo("assemble");
            TerminationAssertions.assertSubmissionFailure(
                    Objects.requireNonNull(result.terminal()).termination());
        } finally {
            global.close();
            executor.shutdownNow();
            rejecting.shutdownNow();
        }
    }

    @Test
    void combineFailsSubmissionOnRejectionWithoutRunningTheExecution() throws Exception {
        // The terminal combine never runs on the submitting thread — its submission thread is the
        // join-time convergence callback, and forbidInlineExecution refuses an inline handoff — so
        // a rejection stays SUBMISSION_REJECTED and the combiner never runs.
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ExecutorService rejecting = alwaysRejectingExecutor();
        ParRuntime global = ParRuntime.builder()
                .register(ParId.of("worker"), executor)
                .register(ParId.of("rejecting"), rejecting)
                .build();
        try {
            AtomicInteger combineRuns = new AtomicInteger();
            TaskGroupReport result = global.groupDraft("page", TIMEOUT)
                    .par(TaskKey.<String>named("user"), global.par(ParId.of("worker")), () -> "alice")
                    .combineValues(
                            TaskKey.<String>named("assemble"),
                            global.par(ParId.of("rejecting")),
                            TaskOptions.inheritTimeout(),
                            values -> {
                                combineRuns.incrementAndGet();
                                return "unreachable";
                            })
                    .submitAll()
                    .convergenceFuture()
                    .get(2, TimeUnit.SECONDS);

            assertThat(combineRuns).hasValue(0);
            TerminationAssertions.assertScopeFailed(result.termination());
            assertThat(result.failedTaskName()).isEqualTo("assemble");
            TerminationAssertions.assertSubmissionFailure(
                    Objects.requireNonNull(result.terminal()).termination());
        } finally {
            global.close();
            executor.shutdownNow();
            rejecting.shutdownNow();
        }
    }

    private static ExecutorService alwaysRejectingExecutor() {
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
                return true;
            }

            @Override
            public void execute(Runnable command) {
                throw new RejectedExecutionException("full");
            }
        };
    }

    /**
     * The Error-throwing sibling of {@link #alwaysRejectingExecutor()}: a broken {@code Executor}
     * contract that fails the handoff instead of rejecting it.
     */
    private static ExecutorService alwaysThrowingExecutor() {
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
                return true;
            }

            @Override
            public void execute(Runnable command) {
                throw new AssertionError("executor refuses the handoff");
            }
        };
    }

    @Test
    void combineHandoffThrowsAnErrorStillTerminatesItsFutureAndTheGroup() throws Exception {
        // The combine is submitted from inside a member's completion callback, so a throw there
        // also aborts that member's own barrier increment. The prepare-then-submit kernel fails the
        // combine's future instead of letting the throw escape, which keeps every counted task
        // terminal: nothing is left pending for the group to wait for.
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ExecutorService throwing = alwaysThrowingExecutor();
        ParRuntime global = ParRuntime.builder()
                .register(ParId.of("worker"), executor)
                .register(ParId.of("throwing"), throwing)
                .build();
        try {
            AtomicInteger combineRuns = new AtomicInteger();
            TaskGroup<String> group = global.groupDraft("page", TIMEOUT)
                    .par(TaskKey.<String>named("user"), global.par(ParId.of("worker")), () -> "alice")
                    .combineValues(TaskKey.<String>named("assemble"), global.par(ParId.of("throwing")), values -> {
                        combineRuns.incrementAndGet();
                        return "unreachable";
                    })
                    .submitAll();

            TaskGroupReport result = group.convergenceFuture().get(10, TimeUnit.SECONDS);
            assertThat(combineRuns).hasValue(0);
            TerminationAssertions.assertScopeFailed(result.termination());
            assertThat(result.failedTaskName()).isEqualTo("assemble");
            TerminationAssertions.assertSubmissionFailure(
                    Objects.requireNonNull(result.terminal()).termination());
            assertThatThrownBy(() -> declaredTerminal(group).get(1, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(SubmissionException.class);
        } finally {
            global.close();
            executor.shutdownNow();
            throwing.shutdownNow();
        }
    }

    @Test
    void groupCancelSkipsUnstartedCombine() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        CountDownLatch running = new CountDownLatch(1);
        try {
            AtomicInteger combineRuns = new AtomicInteger();
            TaskGroup<String> group = global.groupDraft("page", TIMEOUT)
                    .par(TaskKey.<Integer>named("slow"), global.par(ParId.of("worker")), () -> {
                        running.countDown();
                        Thread.sleep(10_000);
                        return 1;
                    })
                    .combineValues(TaskKey.<String>named("assemble"), global.par(ParId.of("worker")), values -> {
                        combineRuns.incrementAndGet();
                        return "unreachable";
                    })
                    .submitAll();
            running.await(2, TimeUnit.SECONDS);
            group.cancel();
            TaskGroupReport result = group.convergenceFuture().get(2, TimeUnit.SECONDS);

            assertThat(combineRuns).hasValue(0);
            assertThat(declaredTerminal(group).isCancelled()).isTrue();
            TerminationAssertions.assertScopeCancelled(
                    result.termination(), CancellationReason.Kind.CANCELLED_BY_CALLER);
            TerminationAssertions.assertCancelled(
                    Objects.requireNonNull(result.terminal()).termination(),
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void combineOwnDeadlineEscalatesToGroupTimeout() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try {
            TaskGroupReport result = global.groupDraft("page", TIMEOUT)
                    .par(TaskKey.<String>named("user"), global.par(ParId.of("worker")), () -> "alice")
                    .combineValues(
                            TaskKey.<String>named("assemble"),
                            global.par(ParId.of("worker")),
                            TaskOptions.timeout(Duration.ofMillis(100)),
                            values -> {
                                Thread.sleep(10_000);
                                return "unreachable";
                            })
                    .submitAll()
                    .convergenceFuture()
                    .get(5, TimeUnit.SECONDS);

            TerminationAssertions.assertScopeCancelled(result.termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
            TerminationAssertions.assertCancelled(
                    Objects.requireNonNull(result.terminal()).termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
            TerminationAssertions.assertSuccess(
                    Objects.requireNonNull(result.members().get("user")).termination());
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void combineReceivesTheAssembledMemberValuesInDeclarationOrder() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try {
            TaskKey<String> user = TaskKey.named("user");
            TaskKey<Integer> count = TaskKey.named("count");
            TaskGroup<String> group = global.groupDraft("page", TIMEOUT)
                    .par(user, global.par(ParId.of("worker")), () -> null)
                    .par(count, global.par(ParId.of("worker")), () -> 41)
                    .combine(TaskKey.<String>named("assemble"), global.par(ParId.of("worker")), values -> {
                        assertThat(values.valueOf(user)).isNull();
                        assertThat(values.valueOf(count)).isEqualTo(41);
                        return "ok";
                    })
                    .submitAll();

            assertThat(declaredTerminal(group).get(2, TimeUnit.SECONDS)).isEqualTo("ok");
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void valueCombineKeepsAOneMemberNullValueAddressable() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try {
            TaskKey<String> only = TaskKey.named("only");
            AtomicReference<GroupValues> seenInput = new AtomicReference<>();
            TaskGroupResult<String> result = global.group("single", TIMEOUT)
                    .par(only, global.par(ParId.of("worker")), () -> null)
                    .combineValues(TaskKey.<String>named("assemble"), global.par(ParId.of("worker")), values -> {
                        GroupValues received = com.google.common.base.Preconditions.checkNotNull(values);
                        seenInput.set(received);
                        assertThat(received.valueOf(only)).isNull();
                        return "ok";
                    })
                    .runAll();

            assertThat(result.terminationKindCounts()).containsEntry(TaskTermination.Kind.SUCCESS, 2);
            assertThat(seenInput.get()).isNotNull();
            assertThat(result.terminalValueOrThrow()).isEqualTo("ok");
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @SuppressWarnings("NullAway")
    @Test
    void combineDeclarationIsValidatedEarly() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try {
            Par worker = global.par(ParId.of("worker"));
            GroupDraft.Step step =
                    global.groupDraft("page", TIMEOUT).par(TaskKey.<String>named("user"), worker, () -> "value");

            assertThatThrownBy(() -> step.combineValues(TaskKey.<String>named(null), worker, values -> "unused"))
                    .isInstanceOf(NullPointerException.class);
            assertThatThrownBy(() -> step.combineValues(TaskKey.<String>named("assemble"), null, values -> "unused"))
                    .isInstanceOf(NullPointerException.class);
            assertThatThrownBy(() -> step.combineValues(TaskKey.<String>named(" "), worker, values -> "unused"))
                    .isInstanceOf(IllegalArgumentException.class);

            GroupDraft.Combined<String> combined =
                    step.combineValues(TaskKey.<String>named("assemble"), worker, values -> "ok");
            // One combine per group: the successful combine consumed the stage, so any further
            // combine() off that reference fails before name or owner validation.
            assertThatThrownBy(() -> step.combineValues(TaskKey.<String>named("user"), worker, values -> "unused"))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> step.combineValues(TaskKey.<String>named("second"), worker, values -> "unused"))
                    .isInstanceOf(IllegalStateException.class);
            // The rejected declarations left nothing behind: the submitted group holds exactly the
            // one member and the one combine declared above.
            TaskGroupReport result = combined.submitAll().convergenceFuture().get(2, TimeUnit.SECONDS);
            assertThat(result.members().keySet()).containsExactly("user");
            TerminationAssertions.assertScopeSucceeded(result.termination());
            assertThat(Objects.requireNonNull(result.terminal()).taskName()).isEqualTo("assemble");
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void aCombineDeclaredAfterAMemberCannotReuseItsName() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try {
            Par worker = global.par(ParId.of("worker"));
            GroupDraft.Step step = global.groupDraft("page", TIMEOUT)
                    .par(TaskKey.<String>named("assemble"), worker, () -> "member-value");

            // The name-uniqueness rule is symmetric: a combine declared after a member cannot take
            // the member's name, and the failed declaration leaves no combine behind.
            assertThatThrownBy(() -> step.combineValues(TaskKey.<String>named("assemble"), worker, values -> "unused"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("duplicate name 'assemble'");

            TaskGroupReport result = step.combineValues(
                            TaskKey.<String>named("assemble-page"), worker, values -> "unused")
                    .submitAll()
                    .convergenceFuture()
                    .get(2, TimeUnit.SECONDS);
            assertThat(result.members().keySet()).containsExactly("assemble");
            assertThat(Objects.requireNonNull(result.terminal()).taskName()).isEqualTo("assemble-page");
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void groupDeadlineCoversTheCombineExecutionWithoutResettingTheBudget() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try {
            // The members finish quickly; the combine then sleeps past the group deadline: the
            // group reports TIMEOUT, proving the fan-out wait and the combine share one budget.
            TaskGroupReport result = global.groupDraft("page", Duration.ofMillis(100))
                    .par(TaskKey.<String>named("user"), global.par(ParId.of("worker")), () -> "alice")
                    .combineValues(TaskKey.<String>named("assemble"), global.par(ParId.of("worker")), values -> {
                        Thread.sleep(10_000);
                        return "unreachable";
                    })
                    .submitAll()
                    .convergenceFuture()
                    .get(5, TimeUnit.SECONDS);

            TerminationAssertions.assertScopeCancelled(result.termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
            TerminationAssertions.assertCancelled(
                    Objects.requireNonNull(result.terminal()).termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
            TerminationAssertions.assertSuccess(
                    Objects.requireNonNull(result.members().get("user")).termination());
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }
}
