package io.github.monadrome.parallelinscope;

import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mockStatic;

import com.google.common.util.concurrent.AbstractFuture;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

/**
 * Completion contract of {@link TaskGroup#valuesFuture()}:
 * future settles exactly once when the group converges and never stays pending, so a caller that
 * waits on it can always tell success, failure, and cancellation apart.
 *
 * <p>Two of these are regression tests for defects that the rest of the suite could not see: the
 * future is a read-only view (a caller's own {@code cancel} must not overwrite a successful
 * group's publication), and an {@link Error} escaping a caller's listener must not strand
 * {@code completionFuture()} — Guava's listener fan-out catches {@code RuntimeException} but not
 * {@code Error}.
 */
class TaskGroupValuesFutureTest {
    private static final TaskKey<Integer> KEY_SECOND_INTEGER = TaskKey.named("second");

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedValuesConstructionCancelsValuesBeforeConvergenceEvenIfAListenerThrows(boolean listenerFails)
            throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        SettableFuture<Integer> source = SettableFuture.create();
        try (ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build()) {
            TaskGroup<Void> group = global.groupDraft("values", TIMEOUT)
                    .adopt(KEY_SECOND_INTEGER, source)
                    .submitAll();
            AtomicBoolean cancelledAtConvergence = new AtomicBoolean();
            group.convergenceFuture()
                    .addListener(
                            () -> cancelledAtConvergence.set(
                                    group.valuesFuture().isCancelled()),
                            directExecutor());
            AssertionError publication = new AssertionError("values unavailable");
            LinkageError listener = new LinkageError("values listener failed");
            AtomicBoolean listenerRan = new AtomicBoolean();
            if (listenerFails) {
                group.valuesFuture()
                        .addListener(
                                () -> {
                                    listenerRan.set(true);
                                    throw listener;
                                },
                                directExecutor());
            }

            try (var log = new FailureLog(TaskGroup.class)) {
                boolean settled = CancellationFailureProbe.whileLocked(publication, () -> {
                    // Install the mock on the settling thread. thenThrow would lock the error to fill its stack.
                    try (MockedStatic<GroupValues> factory = mockStatic(GroupValues.class)) {
                        factory.when(() -> GroupValues.of(any(), any(), any())).thenAnswer(call -> {
                            throw publication;
                        });
                        return source.set(7);
                    }
                });
                assertThat(settled).isTrue();
                String failed = "TaskGroup 'values' could not publish its values due to java.lang.AssertionError";
                if (listenerFails) {
                    assertThat(log.messages())
                            .containsExactly(
                                    "TaskGroup 'values' values cancellation failed with java.lang.LinkageError",
                                    failed);
                } else {
                    assertThat(log.messages()).containsExactly(failed);
                }
                assertThat(log.records()).allMatch(record -> record.getLevel().equals(Level.SEVERE));
            }
            assertThat(group.valuesFuture().isCancelled()).isTrue();
            assertThat(group.convergenceFuture().isDone()).isTrue();
            assertThat(cancelledAtConvergence).isTrue();
            assertThat(listenerRan.get()).isEqualTo(listenerFails);
            assertThat(publication.getSuppressed()).isEmpty();
            TerminationAssertions.assertScopeSucceeded(
                    group.convergenceFuture().get(2, TimeUnit.SECONDS).termination());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void aSuccessfulGroupPublishesItsOrderedValues() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try (TaskGroup<Void> group = global.groupDraft("page", TIMEOUT)
                .par(TaskKey.<String>named("user"), global.par(ParId.of("worker")), () -> "alice")
                .par(TaskKey.<Integer>named("count"), global.par(ParId.of("worker")), () -> 41)
                .submitAll()) {
            GroupValues values = group.valuesFuture().get(2, TimeUnit.SECONDS);

            assertThat(values.size()).isEqualTo(2);
            assertThat(values.valueAt(0)).isEqualTo("alice");
            assertThat(values.valueOf("count")).isEqualTo(41);
            assertThatThrownBy(() -> values.valueAt(values.size()))
                    .isInstanceOf(IndexOutOfBoundsException.class)
                    .hasMessageContaining("out of bounds for a group");
            // The values view prints only the member count; member names and values stay readable
            // through the accessors.
            assertThat(values).hasToString("GroupValues[size=2]");
            TerminationAssertions.assertScopeSucceeded(
                    group.convergenceFuture().get(2, TimeUnit.SECONDS).termination());
            // The documented ordering invariant: a done completion future implies a done values
            // future, so a reader of both never sees a converged group with pending values.
            assertThat(group.valuesFuture().isDone()).isTrue();
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void aFailingMemberFailsTheValuesFutureWithThatFailureAsTheCause() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        IllegalStateException boom = new IllegalStateException("boom");
        try (TaskGroup<Void> group = global.groupDraft("page", TIMEOUT)
                .par(TaskKey.<String>named("user"), global.par(ParId.of("worker")), () -> {
                    throw boom;
                })
                .submitAll()) {
            TerminationAssertions.assertScopeFailed(
                    group.convergenceFuture().get(2, TimeUnit.SECONDS).termination());

            // Settled, not stranded: the failure reaches the caller as a cause, never as a hang.
            assertThat(group.valuesFuture().isDone()).isTrue();
            assertThatThrownBy(() -> group.valuesFuture().get(2, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCause(boom);
            // The view renders its own Guava-style envelope; the failure renders as its type only.
            assertThat(group.valuesFuture().toString())
                    .startsWith("ReadOnlyView@")
                    .contains("status=FAILURE, cause=[java.lang.IllegalStateException]")
                    .doesNotContain("boom");
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void valuesFollowDeclarationOrderNotCompletionOrder() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        CountDownLatch secondSettled = new CountDownLatch(1);
        TaskGroup<Void> group = global.groupDraft("page", TIMEOUT)
                .par(TaskKey.<String>named("first"), global.par(ParId.of("worker")), () -> {
                    // Two workers, so this one blocks while the member declared after it finishes.
                    if (!secondSettled.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("the second member never settled");
                    }
                    return "declared-first";
                })
                .par(KEY_SECOND_INTEGER, global.par(ParId.of("worker")), () -> 42)
                .submitAll();
        try {
            // The order is forced by this thread observing the second member's *future* complete,
            // not by a latch its execution counts down on its way out. Releasing from inside the second
            // execution would only order the executions: the first future could still settle first, and an
            // implementation that assembled values in completion order would pass.
            assertThat(group.futureOf(KEY_SECOND_INTEGER).get(5, TimeUnit.SECONDS))
                    .isEqualTo(42);
            secondSettled.countDown();
            GroupValues values = group.valuesFuture().get(5, TimeUnit.SECONDS);

            assertThat(values.valueAt(0)).isEqualTo("declared-first");
            assertThat(values.valueOf("second")).isEqualTo(42);
            assertThat(values.valueAt(0)).isEqualTo("declared-first");
            assertThat(values.valueAt(1)).isEqualTo(42);
        } finally {
            secondSettled.countDown();
            group.close();
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void aFailingCombineFailsTheValuesFutureWithTheCombinesOwnFailure() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        IllegalStateException boom = new IllegalStateException("combine boom");
        try (TaskGroup<String> group = global.groupDraft("page", TIMEOUT)
                .par(TaskKey.<String>named("user"), global.par(ParId.of("worker")), () -> "alice")
                .combineValues(TaskKey.<String>named("assemble"), global.par(ParId.of("worker")), values -> {
                    throw boom;
                })
                .submitAll()) {
            TaskGroupReport result = group.convergenceFuture().get(2, TimeUnit.SECONDS);
            TerminationAssertions.assertScopeFailed(result.termination());
            assertThat(result.failedTaskName()).isEqualTo("assemble");

            // The terminal is not a member, so this is the case that proves the recorded failure is
            // looked up across both: a lookup that only consulted the member map would cancel the
            // values future here instead of failing it with the combine's own cause.
            assertThat(group.valuesFuture().isDone()).isTrue();
            assertThatThrownBy(() -> group.valuesFuture().get(2, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCause(boom);
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void aDirectGroupCancellationCancelsTheValuesFuture() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            TaskGroup<Void> group = global.groupDraft("page", TIMEOUT)
                    .par(TaskKey.<String>named("user"), global.par(ParId.of("worker")), () -> {
                        started.countDown();
                        release.await(10, TimeUnit.SECONDS);
                        return "late";
                    })
                    .submitAll();
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();

            group.cancel();

            assertThat(group.valuesFuture().isCancelled()).isTrue();
            assertThatThrownBy(() -> group.valuesFuture().get(2, TimeUnit.SECONDS))
                    .isInstanceOf(CancellationException.class);
        } finally {
            release.countDown();
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void aGroupDeadlineWithNoRecordedFailureCancelsTheValuesFuture() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        CountDownLatch release = new CountDownLatch(1);
        try {
            TaskGroup<Void> group = global.groupDraft("page", Duration.ofMillis(150))
                    .par(TaskKey.<String>named("user"), global.par(ParId.of("worker")), () -> {
                        release.await(10, TimeUnit.SECONDS);
                        return "late";
                    })
                    .submitAll();

            TerminationAssertions.assertScopeCancelled(
                    group.convergenceFuture().get(2, TimeUnit.SECONDS).termination(),
                    CancellationReason.Kind.DEADLINE_EXCEEDED);
            // A deadline is a cancellation, not a failure: there is no throwable to hand back.
            assertThat(group.valuesFuture().isCancelled()).isTrue();
        } finally {
            release.countDown();
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void anEmptyGroupPublishesAnEmptyValuesView() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try (TaskGroup<Void> group = global.groupDraft("empty", TIMEOUT).submitAll()) {
            GroupValues values = group.valuesFuture().get(2, TimeUnit.SECONDS);

            assertThat(values.size()).isZero();
            assertThat(values.size()).isZero();
            TerminationAssertions.assertScopeSucceeded(
                    group.convergenceFuture().get(2, TimeUnit.SECONDS).termination());
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void valuesFutureIsReadOnlyAndSurvivesACallersCancelAttempt() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            TaskGroup<Void> group = global.groupDraft("page", TIMEOUT)
                    .par(TaskKey.<String>named("user"), global.par(ParId.of("worker")), () -> {
                        started.countDown();
                        release.await(10, TimeUnit.SECONDS);
                        return "value";
                    })
                    .submitAll();

            // Wait until the execution is provably running, so the cancel below lands while the group is
            // still in flight. A cancel attempted after the group had already converged would be
            // refused by any future at all, including a raw sink, and the test would then pass
            // against the unfixed code purely because it lost the race.
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            // The group's own publication is not the caller's to cancel: the view refuses. Without that, a cancel here
            // would win
            // the race against convergence and a group that finished SUCCESS would report
            // CancellationException from get().
            assertThat(group.valuesFuture().cancel(true)).isFalse();
            release.countDown();

            assertThat(group.valuesFuture().get(2, TimeUnit.SECONDS).valueAt(0)).isEqualTo("value");
        } finally {
            release.countDown();
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void aValuesListenerExceptionIsReportedByTypeBeforeConvergence() throws Exception {
        var source = SettableFuture.<Integer>create();
        try (var runtime = ParRuntime.builder().build();
                var group = runtime.groupDraft("values", TIMEOUT)
                        .adopt(KEY_SECOND_INTEGER, source)
                        .submitAll();
                var log = new FailureLog(AbstractFuture.class, FailurePreservingFuture.class)) {
            var convergence = group.convergenceFuture();
            var pendingAtListener = new AtomicBoolean();
            group.valuesFuture()
                    .addListener(
                            () -> {
                                pendingAtListener.set(!convergence.isDone());
                                throw new IllegalArgumentException("listener detail");
                            },
                            directExecutor());

            assertThat(source.set(7)).isTrue();

            assertThat(pendingAtListener).isTrue();
            assertThat(log.messages())
                    .containsExactly("Future listener dispatch failed with java.lang.IllegalArgumentException");
            assertThat(group.valuesFuture().get(2, TimeUnit.SECONDS).valueAt(0)).isEqualTo(7);
            TerminationAssertions.assertScopeSucceeded(
                    convergence.get(2, TimeUnit.SECONDS).termination());
        }
    }

    @Test
    void anErrorFromAValuesListenerDoesNotStrandTheCompletionFuture() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            TaskGroup<Void> group = global.groupDraft("page", TIMEOUT)
                    .par(TaskKey.<String>named("user"), global.par(ParId.of("worker")), () -> {
                        started.countDown();
                        release.await(10, TimeUnit.SECONDS);
                        return "value";
                    })
                    .submitAll();
            // The listener must be in place before publication, and the execution must be running, so the
            // Error is guaranteed to be raised on the converging thread instead of the registration
            // racing the publication.
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            group.valuesFuture()
                    .addListener(
                            () -> {
                                throw new AssertionError("listener boom");
                            },
                            directExecutor());
            release.countDown();

            // The value is published before the listeners run, so both facts must hold: the values
            // are readable, and convergence still publishes the completion future.
            assertThat(group.valuesFuture().get(2, TimeUnit.SECONDS).valueAt(0)).isEqualTo("value");
            TerminationAssertions.assertScopeSucceeded(
                    group.convergenceFuture().get(2, TimeUnit.SECONDS).termination());
        } finally {
            release.countDown();
            global.close();
            executor.shutdownNow();
        }
    }
}
