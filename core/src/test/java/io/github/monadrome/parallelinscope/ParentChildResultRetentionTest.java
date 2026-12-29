package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.PreparedStates.Terminal;
import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Reference-retention contract between a running parent scope and its completed child scopes: the
 * parent's cancellation tree must not keep child business results alive.
 *
 * <p>A parent execution that loops over child scopes, consuming and discarding each page of results,
 * used to retain every historical child result through the parent token's listener list until the
 * parent token itself finished. Retention must instead track the currently active child scopes,
 * not the history of successful ones.
 */
class ParentChildResultRetentionTest {

    private static final int CHILDREN = 16;
    private static final int PAYLOAD_BYTES = 1024 * 1024;

    /**
     * A parent scope stays open while sixteen child scopes complete successfully; the consumed
     * child payloads must become collectable without waiting for the parent to finish. Fails on the
     * pre-fix implementation, where the parent's pending listener list pins every completed child
     * token together with the success list carried by the child's {@code futureToken}.
     */
    @Test
    void completedChildResultsAreCollectableWhileParentScopeRuns() throws Exception {
        ExecutorService parentPool = Executors.newSingleThreadExecutor();
        ExecutorService childPool = MoreExecutors.newDirectExecutorService();
        ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("parent"), parentPool)
                .register(ParId.of("child"), childPool)
                .build();
        CountDownLatch prepared = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<WeakReference<byte[]>> references = Collections.synchronizedList(new ArrayList<>());
        Thread caller = new Thread(() -> {
            try {
                TaskBatchResult<?> unused = runtime.par(ParId.of("parent"))
                        .batch("parent", Duration.ofSeconds(30))
                        .map(Collections.singletonList(1), ignored -> {
                            for (int i = 0; i < CHILDREN; i++) {
                                references.add(new WeakReference<>(childPage(runtime.par(ParId.of("child")))));
                            }
                            prepared.countDown();
                            Uninterruptibles.awaitUninterruptibly(release);
                            return 1;
                        })
                        .runAll();
            } finally {
                prepared.countDown();
            }
        });
        caller.setDaemon(true);
        caller.start();
        try {
            assertThat(prepared.await(5, TimeUnit.SECONDS))
                    .as("parent scope did not prepare its child calls")
                    .isTrue();
            assertThat(references)
                    .as("the retention check is vacuous unless every child payload was recorded")
                    .hasSize(CHILDREN);

            awaitCollectable(references);

            assertThat(caller.isAlive())
                    .as("the parent scope must still be running when retention is checked")
                    .isTrue();
        } finally {
            release.countDown();
            caller.join(5000);
            runtime.close();
            parentPool.shutdownNow();
            childPool.shutdownNow();
        }
    }

    /**
     * The parent cancellation link must stay live while the child scope is running: cancelling the
     * parent token from outside still propagates into a child scope whose execution has not finished.
     */
    @Test
    void parentCancelWhileChildScopeRunsStillPropagates() throws Exception {
        ExecutorService parentPool = Executors.newSingleThreadExecutor();
        ExecutorService childPool = Executors.newSingleThreadExecutor();
        ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("parent"), parentPool)
                .register(ParId.of("child"), childPool)
                .build();
        AtomicReference<CancellationToken> parentToken = new AtomicReference<>();
        AtomicReference<String> childReport = new AtomicReference<>();
        AtomicBoolean childInterrupted = new AtomicBoolean();
        CountDownLatch childEntered = new CountDownLatch(1);
        CountDownLatch releaseChild = new CountDownLatch(1);
        Thread caller = new Thread(() -> {
            TaskBatchResult<?> unused = runtime.par(ParId.of("parent"))
                    .batch("parent", Duration.ofSeconds(30))
                    .map(Collections.singletonList(1), ignored -> {
                        parentToken.set(java.util.Objects.requireNonNull(TaskExecutionContext.current())
                                .multiTaskContext()
                                .cancellationToken());
                        childReport.set(runtime.par(ParId.of("child"))
                                .batch("child", Duration.ofSeconds(30))
                                .map(Collections.singletonList(1), value -> {
                                    childEntered.countDown();
                                    try {
                                        releaseChild.await();
                                        return value;
                                    } catch (InterruptedException interrupted) {
                                        childInterrupted.set(true);
                                        Thread.currentThread().interrupt();
                                        return value;
                                    }
                                })
                                .runAll()
                                .reportString());
                        return 1;
                    })
                    .runAll();
        });
        caller.setDaemon(true);
        caller.start();
        try {
            assertThat(childEntered.await(5, TimeUnit.SECONDS))
                    .as("child scope did not start")
                    .isTrue();
            CancellationToken parent = parentToken.get();
            assertThat(parent).isNotNull();

            parent.cancel();

            awaitTrue(childInterrupted);
            awaitReported(childReport);
            assertThat(childReport.get())
                    .as("child scope should report cancellation, not success")
                    .doesNotStartWith("SUCCESS");
        } finally {
            releaseChild.countDown();
            caller.join(5000);
            runtime.close();
            parentPool.shutdownNow();
            childPool.shutdownNow();
        }
    }

    /**
     * Child-reference release is deterministic and must not wait for GC: once a child token commits
     * its own cancellation, its parent cancellation link no longer reaches the child.
     */
    @Test
    void terminalChildIsReleasedFromParentCancellationLinkDeterministically() throws Exception {
        PreparedStates.TokenPair tokens = PreparedStates.parentChild();
        CancellationToken child = tokens.child();

        assertThat(tokens.parent().linkedChildCount()).isOne();
        child.cancel();

        assertThat(tokens.parent().linkedChildCount())
                .as("a terminal child token must not remain reachable from its parent cancellation link")
                .isZero();
    }

    /**
     * A child that joins an already cancelled parent accepts cancellation during construction
     * and releases its link even if the parent broadcast has finished.
     */
    @Test
    void childCreatedFromAlreadyCancelledParentIsReleasedDuringConstruction() throws Exception {
        PreparedStates.TokenPair tokens = PreparedStates.parentChildWithCancelledParent();
        CancellationToken child = tokens.child();

        assertThat(child.state()).isEqualTo(CancellationToken.State.PROPAGATED_CANCELLED);
        assertThat(tokens.parent().linkedChildCount())
                .as("the inline propagated cancellation must release the child reference installed in the constructor")
                .isZero();
    }

    @Test
    void nestedEmptyBatchesDoNotAddParentCancellationListeners() throws Exception {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ParRuntime runtime =
                ParRuntime.builder().register(ParId.of("parent"), direct).build();
        try {
            Par par = runtime.par(ParId.of("parent"));
            TaskFuture<Integer> parent = par.submit(
                    "parent",
                    () -> {
                        CancellationToken token = java.util.Objects.requireNonNull(TaskExecutionContext.current())
                                .multiTaskContext()
                                .cancellationToken();
                        int listenersBefore = token.linkedChildCount();
                        assertThat(par.batchInheriting("null-child")
                                        .map(null, value -> value)
                                        .runAll()
                                        .valuesOrThrow())
                                .isEmpty();
                        assertThat(par.batchInheriting("empty-child")
                                        .map(Collections.emptyList(), value -> value)
                                        .runAll()
                                        .valuesOrThrow())
                                .isEmpty();
                        assertThat(token.linkedChildCount()).isEqualTo(listenersBefore);
                        return 1;
                    },
                    TaskOptions.timeout(Duration.ofSeconds(30)));

            assertThat(parent.get(5, TimeUnit.SECONDS)).isEqualTo(1);
        } finally {
            runtime.close();
            direct.shutdownNow();
        }
    }

    /** A rejected registration leaves the parent active. Inspect its one child link before it drains. */
    @ParameterizedTest
    @EnumSource(Terminal.class)
    void failedStartReleasesChildWhileParentRemainsActive(Terminal terminal) throws Exception {
        Exception failure = new Exception("refused");
        verifyFailedChild(
                ParRuntime.builder(),
                par -> assertThatThrownBy(() -> terminal.run(
                                par,
                                PreparedStates.failingSignal(SettableFuture.create(), failure),
                                Duration.ZERO,
                                () -> "unexpected"))
                        .isSameAs(failure));
    }

    @ParameterizedTest
    @EnumSource(Terminal.class)
    void failedDeadlineBindReleasesChildAfterRequestRegistration(Terminal terminal) throws Exception {
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
        timer.shutdown();
        SettableFuture<Void> signal = SettableFuture.create();
        verifyFailedChild(
                ParRuntime.builder().timeoutScheduler(timer),
                par -> assertThatThrownBy(() -> terminal.run(par, signal, Duration.ZERO, () -> "unexpected"))
                        .isInstanceOf(RejectedExecutionException.class));
        assertThat(signal.set(null)).isTrue();
    }

    @ParameterizedTest
    @EnumSource(
            value = Terminal.class,
            names = {"BATCH_COMBINE", "GROUP_COMBINE"})
    void preparationFailureBeforeBindingReleasesChild(Terminal terminal) throws Exception {
        verifyFailedChild(ParRuntime.builder(), par -> {
            Par combine = org.mockito.Mockito.spy(par);
            IllegalStateException failure = new IllegalStateException("combine unavailable");
            org.mockito.Mockito.doThrow(failure).when(combine).executorRuntime();
            assertThatThrownBy(() -> {
                        if (terminal == Terminal.BATCH_COMBINE) {
                            par.batchInheriting("child")
                                    .map(Collections.singleton(1), i -> i)
                                    .combine(combine, values -> 2)
                                    .runAll();
                        } else {
                            par.runtime()
                                    .groupInheriting("child")
                                    .par(TaskKey.<Integer>named("member"), par, () -> 1)
                                    .combine(TaskKey.named("result"), combine, values -> 2)
                                    .runAll();
                        }
                    })
                    .isSameAs(failure);
        });
    }

    private static void verifyFailedChild(ParRuntime.Builder builder, java.util.function.Consumer<Par> attempt)
            throws Exception {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ParId id = ParId.of("worker");
        TaskExecutionContext parent = PreparedStates.singleTaskContext("parent");
        CancellationToken token = parent.multiTaskContext().cancellationToken();
        TaskExecutionContext previous = TaskExecutionContext.install(parent);
        try (ParRuntime runtime = builder.register(id, direct).build()) {
            attempt.accept(runtime.par(id));
            verifyReleasedOnlyChild(token);
            runtime.close();
            assertThat(runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
        } finally {
            TaskExecutionContext.restore(previous);
            token.cancel();
            direct.shutdownNow();
        }
    }

    private static void verifyReleasedOnlyChild(CancellationToken token) {
        assertThat(token.state()).isEqualTo(CancellationToken.State.RUNNING);
        assertThat(token.linkedChildCount()).isZero();
    }

    private static byte[] childPage(Par child) {
        try {
            return child.batch("child", Duration.ofSeconds(10))
                    .map(Collections.singletonList(1), value -> new byte[PAYLOAD_BYTES])
                    .runAll()
                    .valuesOrThrow()
                    .get(0);
        } catch (Exception failure) {
            throw new RuntimeException(failure);
        }
    }

    /** Forces collection until every reference clears or the bounded window expires. */
    private static void awaitCollectable(List<WeakReference<byte[]>> references) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        int live = references.size();
        while (System.nanoTime() < deadline) {
            System.gc();
            live = 0;
            for (WeakReference<byte[]> reference : references) {
                if (reference.get() != null) {
                    live++;
                }
            }
            if (live == 0) {
                return;
            }
            Thread.sleep(50);
        }
        assertThat(live)
                .as("parent cancellation tree must not retain %s completed child payloads", live)
                .isZero();
    }

    /** Waits for the synchronous child exit to publish its report. */
    private static void awaitReported(AtomicReference<String> report) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (report.get() == null && System.nanoTime() < deadline) {
            Thread.sleep(1L);
        }
        assertThat(report.get()).isNotNull();
    }

    /** Waits for a flag without relying on a fixed sleep. */
    private static void awaitTrue(AtomicBoolean value) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!value.get() && System.nanoTime() < deadline) {
            Thread.sleep(1L);
        }
        assertThat(value).isTrue();
    }
}
