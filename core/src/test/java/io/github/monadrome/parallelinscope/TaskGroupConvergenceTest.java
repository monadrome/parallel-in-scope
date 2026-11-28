package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.MoreExecutors;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * Concurrency probes for the lock-free convergence path: I2 (one failure name fixes the group for
 * good) and I5 (the barrier publishes every member's classification and timestamps before the
 * snapshot is taken).
 *
 * <p>Both probes assert with bounded timeouts on purpose. A broken barrier stalls the completion
 * future rather than throwing, so an unbounded wait would hang the whole suite instead of failing
 * the test.
 *
 * <p>The visibility probe is meaningful on hardware with a weak memory model. On x86 (TSO) the
 * store buffer alone almost never reorders these writes, so a missing happens-before edge is
 * unlikely to reproduce there; Apple Silicon is where it shows.
 *
 * <p>Only the barrier probe below discriminates against the previous locked implementation — the
 * locked version also fixed one failure name and published every classification, so the two
 * rounds-based probes pass on both. They are regression coverage for the contract (and for a
 * future rewrite of the mechanism), not a before/after pair; the defect they would catch is a
 * convergence that reads a member mid-update.
 */
class TaskGroupConvergenceTest {
    private static final TaskKey<Integer> KEY_SIBLING_INTEGER = TaskKey.named("sibling");
    private static final TaskKey<Integer> KEY_CANCELLED_INTEGER = TaskKey.named("cancelled");

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final int MEMBERS = 4;
    private static final int ROUNDS = 200;

    @Test
    void theFirstFailedMemberInDeclarationOrderNamesTheGroupUnderConcurrentMemberFailures() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(MEMBERS);
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        // The group bind aggregates member futures, so a run with several failing members makes
        // Guava log a SEVERE "more than one input Future failure" per extra failure. This loop
        // provokes that deliberately and its own assertions cover the behavior, so the noise is
        // muted for the duration and the level restored afterward.
        Logger aggregateFuture = Logger.getLogger("com.google.common.util.concurrent.AggregateFuture");
        Level previousLevel = aggregateFuture.getLevel();
        try {
            aggregateFuture.setLevel(Level.OFF);
            for (int round = 0; round < ROUNDS; round++) {
                CountDownLatch ready = new CountDownLatch(MEMBERS);
                CountDownLatch fire = new CountDownLatch(1);
                TaskGroup<Void> group = global.groupDraft("first-failure-" + round, TIMEOUT)
                        .par(
                                TaskKey.<Integer>named("m0"),
                                global.par(ParId.of("worker")),
                                failingTaskCode(0, ready, fire))
                        .par(
                                TaskKey.<Integer>named("m1"),
                                global.par(ParId.of("worker")),
                                failingTaskCode(1, ready, fire))
                        .par(
                                TaskKey.<Integer>named("m2"),
                                global.par(ParId.of("worker")),
                                failingTaskCode(2, ready, fire))
                        .par(
                                TaskKey.<Integer>named("m3"),
                                global.par(ParId.of("worker")),
                                failingTaskCode(3, ready, fire))
                        .submitAll();
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                fire.countDown();

                TaskGroupReport result = group.convergenceFuture().get(10, TimeUnit.SECONDS);
                String named = result.failedTaskName();
                TerminationAssertions.assertScopeFailed(result.termination());
                assertThat(named).isIn("m1", "m3");
                TerminationAssertions.assertUserFailure(
                        Objects.requireNonNull(result.members().get(named)).termination());
                // The name is the first failed member in declaration order, whichever settled first,
                // and the scope termination names the same member.
                boolean firstFailed = Objects.requireNonNull(result.members().get("m1"))
                                .termination()
                                .kind()
                        == TaskTermination.Kind.FAILED;
                assertThat(named).isEqualTo(firstFailed ? "m1" : "m3");
                assertThat(result.termination().failedTask()).isEqualTo(named);
            }
        } finally {
            aggregateFuture.setLevel(previousLevel);
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void convergenceSnapshotPublishesEveryMemberClassificationAndTimestamp() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(MEMBERS);
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        try {
            for (int round = 0; round < ROUNDS; round++) {
                CountDownLatch started = new CountDownLatch(MEMBERS);
                CountDownLatch release = new CountDownLatch(1);
                TaskGroup<Void> group = global.groupDraft("visibility-" + round, TIMEOUT)
                        .par(
                                TaskKey.<Integer>named("m0"),
                                global.par(ParId.of("worker")),
                                blockingTaskCode(started, release))
                        .par(
                                TaskKey.<Integer>named("m1"),
                                global.par(ParId.of("worker")),
                                blockingTaskCode(started, release))
                        .par(
                                TaskKey.<Integer>named("m2"),
                                global.par(ParId.of("worker")),
                                blockingTaskCode(started, release))
                        .par(
                                TaskKey.<Integer>named("m3"),
                                global.par(ParId.of("worker")),
                                blockingTaskCode(started, release))
                        .submitAll();
                assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
                release.countDown();

                TaskGroupReport result = group.convergenceFuture().get(10, TimeUnit.SECONDS);
                TerminationAssertions.assertScopeSucceeded(result.termination());
                assertThat(result.members()).hasSize(MEMBERS);
                for (TaskExitObservation<?> member : result.members().values()) {
                    TerminationAssertions.assertSuccess(member.termination());
                    assertThat(member.submitTimeNanos()).isGreaterThan(0L);
                    assertThat(member.startTimeNanos()).isGreaterThan(0L);
                    assertThat(member.endTimeNanos()).isGreaterThan(member.startTimeNanos());
                }
            }
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    /**
     * The group token commits FAIL_FAST before its cascade cancel fires, so a sibling cancelled by
     * the cascade reads the committed fail-fast instead of an uncommitted token. Reversing that
     * order (the cancel-commit-before-cancel race claim) misattributes the siblings to a direct
     * caller cancellation; this probe fails on that reordering. The siblings never return on their
     * own: their futures only complete through the cascade cancel, which makes the attribution
     * window deterministic.
     */
    @Test
    void cascadeCancelledSiblingsReadTheCommittedFailFast() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(3);
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        CountDownLatch ready = new CountDownLatch(3);
        CountDownLatch fire = new CountDownLatch(1);
        CountDownLatch hold = new CountDownLatch(1);
        try {
            TaskGroup<Void> group = global.groupDraft("fail-fast-attribution", TIMEOUT)
                    .par(TaskKey.<Integer>named("trigger"), global.par(ParId.of("worker")), () -> {
                        ready.countDown();
                        fire.await(30, TimeUnit.SECONDS);
                        throw new IllegalStateException("boom-trigger");
                    })
                    .par(TaskKey.<Integer>named("sibling-a"), global.par(ParId.of("worker")), () -> {
                        ready.countDown();
                        hold.await(30, TimeUnit.SECONDS);
                        return 2;
                    })
                    .par(TaskKey.<Integer>named("sibling-b"), global.par(ParId.of("worker")), () -> {
                        ready.countDown();
                        hold.await(30, TimeUnit.SECONDS);
                        return 3;
                    })
                    .submitAll();
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            fire.countDown();

            TaskGroupReport result = group.convergenceFuture().get(10, TimeUnit.SECONDS);
            assertThat(result.failedTaskName()).isEqualTo("trigger");
            TerminationAssertions.assertScopeFailed(result.termination());
            TerminationAssertions.assertUserFailure(
                    Objects.requireNonNull(result.members().get("trigger")).termination());
            TerminationAssertions.assertCancelled(
                    Objects.requireNonNull(result.members().get("sibling-a")).termination(),
                    CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
            TerminationAssertions.assertCancelled(
                    Objects.requireNonNull(result.members().get("sibling-b")).termination(),
                    CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
        } finally {
            hold.countDown();
            global.close();
            executor.shutdownNow();
        }
    }

    /**
     * A user callback runs inside the completing task's own callback chain, and Guava deliberately
     * lets an {@code Error} escape one (its listener executor catches {@code Exception} only). This
     * probe makes that Error detonate between the cascade a member's completion triggers and the
     * member's own barrier increment: the group still has to converge instead of waiting forever
     * for an increment that was skipped on the way out.
     */
    @Test
    void barrierCountsAMemberWhoseCancellationCascadeThrowsAnError() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        CountDownLatch hold = new CountDownLatch(1);
        try {
            TaskGroup<Void> group = global.groupDraft("callback-error", TIMEOUT)
                    .par(KEY_CANCELLED_INTEGER, global.par(ParId.of("worker")), () -> {
                        hold.await();
                        return 1;
                    })
                    .par(KEY_SIBLING_INTEGER, global.par(ParId.of("worker")), () -> {
                        hold.await(30, TimeUnit.SECONDS);
                        return 2;
                    })
                    .submitAll();
            Futures.addCallback(
                    group.futureOf(KEY_SIBLING_INTEGER),
                    new FutureCallback<Integer>() {
                        @Override
                        public void onSuccess(@Nullable Integer result) {}

                        @Override
                        public void onFailure(Throwable failure) {
                            throw new AssertionError("callback detonated");
                        }
                    },
                    MoreExecutors.directExecutor());

            // Cancelling one member directly cascades through the group token into the sibling's
            // future, where the callback above throws before "cancelled" is counted.
            assertThatThrownBy(() -> group.futureOf(KEY_CANCELLED_INTEGER).cancel(true))
                    .isInstanceOf(AssertionError.class);

            TaskGroupReport result = group.convergenceFuture().get(10, TimeUnit.SECONDS);
            TerminationAssertions.assertScopeCancelled(
                    result.termination(), CancellationReason.Kind.CANCELLED_BY_MEMBER);
            TerminationAssertions.assertCancelled(
                    Objects.requireNonNull(result.members().get("cancelled")).termination(),
                    CancellationReason.Kind.CANCELLED_BY_CALLER);
            TerminationAssertions.assertCancelled(
                    Objects.requireNonNull(result.members().get("sibling")).termination(),
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        } finally {
            hold.countDown();
            global.close();
            executor.shutdownNow();
        }
    }

    // Counts this member in as ready, waits for the common fire signal, then fails the odd members:
    // only half of the group fails, so the recorded name has to come from the failing half rather
    // than from any member of the group.
    private static Callable<Integer> failingTaskCode(int index, CountDownLatch ready, CountDownLatch fire) {
        return () -> {
            ready.countDown();
            fire.await(30, TimeUnit.SECONDS);
            if (index % 2 == 1) {
                throw new IllegalStateException("boom-" + index);
            }
            return index;
        };
    }

    // Counts this member in as started, then returns only once the release latch opens.
    private static Callable<Integer> blockingTaskCode(CountDownLatch started, CountDownLatch release) {
        return () -> {
            started.countDown();
            release.await(30, TimeUnit.SECONDS);
            return 1;
        };
    }
}
