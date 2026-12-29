package io.github.monadrome.parallelinscope;

import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mockStatic;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.MockedStatic;

/**
 * Group failure loudness and the member-cancellation cascade: {@code orThrow()} rethrows the
 * recorded failure by kind, and directly cancelling one member reaches its siblings' tokens so the
 * whole group converges instead of stranding the cancelled member's peers.
 */
class TaskGroupCascadeAndLoudFailureTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    @Test
    void orThrowRethrowsAnUncheckedMemberFailureAsIs() throws Exception {
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        IllegalStateException boom = new IllegalStateException("boom");
        try {
            TaskGroupResult<Void> result = global.group("page", TIMEOUT)
                    .par(TaskKey.<String>named("user"), global.par(ParId.of("worker")), () -> {
                        throw boom;
                    })
                    .runAll();

            TerminationAssertions.assertScopeFailed(result.termination());
            assertThatThrownBy(result::orThrow).isSameAs(boom);
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void orThrowWrapsACheckedMemberFailure() throws Exception {
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        Exception checked = new Exception("checked");
        try {
            TaskGroupResult<Void> result = global.group("page", TIMEOUT)
                    .par(TaskKey.<String>named("user"), global.par(ParId.of("worker")), () -> {
                        throw checked;
                    })
                    .runAll();

            assertThatThrownBy(result::orThrow)
                    .isInstanceOf(java.util.concurrent.CompletionException.class)
                    .hasCause(checked);
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void orThrowRethrowsAMemberErrorAsIs() throws Exception {
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        AssertionError fatal = new AssertionError("fatal");
        try {
            TaskGroupResult<Void> result = global.group("page", TIMEOUT)
                    .par(TaskKey.<String>named("user"), global.par(ParId.of("worker")), () -> {
                        throw fatal;
                    })
                    .runAll();

            assertThatThrownBy(result::orThrow).isSameAs(fatal);
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void orThrowSurfacesACancelledGroupAsCancellation() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        CountDownLatch release = new CountDownLatch(1);
        try {
            TaskGroupResult<Void> result = global.group("page", Duration.ofMillis(100))
                    .par(TaskKey.<String>named("user"), global.par(ParId.of("worker")), () -> {
                        release.await(10, TimeUnit.SECONDS);
                        return "late";
                    })
                    .runAll();

            TerminationAssertions.assertScopeCancelled(result.termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
            assertThatThrownBy(result::orThrow)
                    .isInstanceOf(java.util.concurrent.CancellationException.class)
                    .hasMessageContaining("page");
        } finally {
            release.countDown();
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    @Timeout(value = 5, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void theReportsOwnOrThrowFollowsTheSameLoudnessRule() throws Exception {
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        IllegalStateException boom = new IllegalStateException("boom");
        AssertionError fatal = new AssertionError("fatal");
        Exception checked = new Exception("checked");
        try {
            TaskGroupResult<Void> unchecked = global.group("page", TIMEOUT)
                    .par(TaskKey.<String>named("user"), global.par(ParId.of("worker")), () -> {
                        throw boom;
                    })
                    .runAll();
            assertThatThrownBy(unchecked::orThrow).isSameAs(boom);

            TaskGroupResult<Void> errored = global.group("page", TIMEOUT)
                    .par(TaskKey.<String>named("user"), global.par(ParId.of("worker")), () -> {
                        throw fatal;
                    })
                    .runAll();
            assertThatThrownBy(errored::orThrow).isSameAs(fatal);

            TaskGroupResult<Void> wrapped = global.group("page", TIMEOUT)
                    .par(TaskKey.<String>named("user"), global.par(ParId.of("worker")), () -> {
                        throw checked;
                    })
                    .runAll();
            assertThatThrownBy(wrapped::orThrow)
                    .isInstanceOf(java.util.concurrent.CompletionException.class)
                    .hasCause(checked);
        } finally {
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    @Timeout(value = 5, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void theReportsOwnOrThrowSurfacesACancellationShape() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        CountDownLatch release = new CountDownLatch(1);
        try {
            TaskGroupResult<Void> timedOut = global.group("page", Duration.ofMillis(100))
                    .par(TaskKey.<String>named("user"), global.par(ParId.of("worker")), () -> {
                        release.await(10, TimeUnit.SECONDS);
                        return "late";
                    })
                    .runAll();

            TerminationAssertions.assertScopeCancelled(
                    timedOut.termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
            assertThatThrownBy(timedOut::orThrow)
                    .isInstanceOf(java.util.concurrent.CancellationException.class)
                    .hasMessageContaining("page");
        } finally {
            release.countDown();
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void directlyCancellingAMemberCascadesToItsSiblingTokens() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        CountDownLatch bothStarted = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        try {
            TaskGroup<Void> group = global.groupDraft("cascade", TIMEOUT)
                    .par(TaskKey.<Integer>named("first"), global.par(ParId.of("worker")), () -> {
                        bothStarted.countDown();
                        release.await(10, TimeUnit.SECONDS);
                        return 1;
                    })
                    .par(TaskKey.<Integer>named("second"), global.par(ParId.of("worker")), () -> {
                        bothStarted.countDown();
                        release.await(10, TimeUnit.SECONDS);
                        return 2;
                    })
                    .submitAll();
            assertThat(bothStarted.await(2, TimeUnit.SECONDS)).isTrue();

            assertThat(group.futureOf("first").cancel(true)).isTrue();

            // The cascade cancels the sibling's token, which cancels and interrupts its parked
            // execution: the group converges instead of waiting for the untouched member.
            Awaitility.await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> {
                assertThat(group.futureOf("second").isDone()).isTrue();
                assertThat(group.futureOf("second").isCancelled()).isTrue();
            });
            TaskGroupReport report = group.convergenceFuture().get(5, TimeUnit.SECONDS);
            assertThat(report.termination().kind()).isNotEqualTo(ScopeTermination.Kind.SUCCESS);
        } finally {
            release.countDown();
            global.close();
            executor.shutdownNow();
        }
    }

    @Test
    void directCancellationReachesSiblingBeforeAConcurrentGroupCancellationPropagates() throws Exception {
        ExecutorService canceller = Executors.newSingleThreadExecutor();
        CountDownLatch committed = new CountDownLatch(1);
        CountDownLatch propagate = new CountDownLatch(1);
        SettableFuture<Integer> first = SettableFuture.create();
        SettableFuture<Integer> sibling = SettableFuture.create();
        try (ParRuntime runtime =
                ParRuntime.builder().register(ParId.of("worker"), canceller).build()) {
            TaskGroup<Void> group = runtime.groupDraft("cascade", TIMEOUT)
                    .adopt(TaskKey.named("first"), first)
                    .adopt(TaskKey.named("sibling"), sibling)
                    .submitAll();
            Field field = TaskGroup.class.getDeclaredField("groupToken");
            field.setAccessible(true);
            CancellationToken groupToken = (CancellationToken) field.get(group);
            AtomicBoolean callerPaused = new AtomicBoolean();
            AtomicBoolean liveOnEntry = new AtomicBoolean();
            TokenPublicationGate.beforeDelegateCancellation(groupToken, () -> {
                if (groupToken.cancelledByCaller()) {
                    liveOnEntry.set(!sibling.isDone());
                    callerPaused.set(true);
                    committed.countDown();
                    try {
                        SettleSignallingExecutor.await(propagate);
                    } finally {
                        callerPaused.set(false);
                    }
                }
            });

            // Preempt the direct canceller after attribution. Let the caller win the group
            // transition but hold the bridge before it reaches the group outcome.
            try (MockedStatic<TokenOutcomes> attribution = mockStatic(TokenOutcomes.class, call -> {
                Object reason = call.callRealMethod();
                if (reason instanceof CancellationReason
                        && call.getArgument(0) == groupToken
                        && "first".equals(call.getArgument(1))) {
                    canceller.execute(group::cancel);
                    SettleSignallingExecutor.await(committed);
                }
                return reason;
            })) {
                assertThat(first.cancel(true)).isTrue();
            }

            assertThat(liveOnEntry).isTrue();
            // The aggregate alone can cancel the sibling's future. Its pinned termination
            // distinguishes whether the sibling's own token had committed when it settled.
            assertThat(sibling.isCancelled()).isTrue();
            assertThat(callerPaused).isTrue();
            TerminationAssertions.assertCancelled(
                    group.futureOf("sibling").termination(), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
            TerminationAssertions.assertScopeCancelled(
                    group.convergenceFuture().get(2, TimeUnit.SECONDS).termination(),
                    CancellationReason.Kind.CANCELLED_BY_MEMBER);
        } finally {
            propagate.countDown();
            canceller.shutdown();
            assertThat(canceller.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void aValuesPublicationFailureIsLoggedSeverely() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ParRuntime global =
                ParRuntime.builder().register(ParId.of("worker"), executor).build();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Logger kernelLogger = Logger.getLogger(TaskGroup.class.getName());
        List<LogRecord> severe = Collections.synchronizedList(new java.util.ArrayList<>());
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel() == Level.SEVERE) {
                    severe.add(record);
                }
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        kernelLogger.addHandler(capture);
        try {
            TaskGroup<Void> group = global.groupDraft("page", TIMEOUT)
                    .par(TaskKey.<String>named("user"), global.par(ParId.of("worker")), () -> {
                        started.countDown();
                        release.await(10, TimeUnit.SECONDS);
                        return "value";
                    })
                    .submitAll();
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            group.valuesFuture()
                    .addListener(
                            () -> {
                                throw new AssertionError("listener boom");
                            },
                            directExecutor());
            release.countDown();

            // Convergence survives the broken listener, and the publication failure leaves a
            // severe diagnostic naming the group.
            TerminationAssertions.assertScopeSucceeded(
                    group.convergenceFuture().get(5, TimeUnit.SECONDS).termination());
            assertThat(severe)
                    .anySatisfy(record -> assertThat(record.getMessage()).contains("page"));
        } finally {
            release.countDown();
            kernelLogger.removeHandler(capture);
            global.close();
            executor.shutdownNow();
        }
    }
}
