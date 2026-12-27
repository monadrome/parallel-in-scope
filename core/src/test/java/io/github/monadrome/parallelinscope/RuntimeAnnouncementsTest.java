package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.PreparedStates.Terminal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Exercise actual runtime workers, including the application code that thread creation can run. */
@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RuntimeAnnouncementsTest {
    private static final Logger LOG = Logger.getLogger(ParRuntime.class.getName());

    /** A cancelled task may hold a resource needed by application code on the caller. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void zeroGraceReturnsBeforeTheCancelledWorkerReleasesTheCallersContext(boolean customThread) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch exited = new CountDownLatch(1);
        SettableFuture<Void> cancel = SettableFuture.create();
        CompletableFuture<Boolean> inheritedBeforeReturn = new CompletableFuture<>();
        InheritableThreadLocal<String> request = new InheritableThreadLocal<String>() {
            @Override
            protected String childValue(String value) {
                inheritedBeforeReturn.complete(true);
                assertThat(Uninterruptibles.awaitUninterruptibly(exited, 10, TimeUnit.SECONDS))
                        .isTrue();
                return value;
            }
        };
        ExecutorService caller = Executors.newSingleThreadExecutor(command -> new Thread(command) {
            @Override
            public boolean isInterrupted() {
                if (customThread && entered.getCount() == 0 && request.get() != null) {
                    inheritedBeforeReturn.complete(true);
                    assertThat(Uninterruptibles.awaitUninterruptibly(exited, 10, TimeUnit.SECONDS))
                            .isTrue();
                }
                return super.isInterrupted();
            }
        });
        ParId id = ParId.of("caller-context");
        try (ParRuntime runtime = ParRuntime.builder().register(id, pool).build()) {
            // Only warning delivery would need a new worker during the terminal call.
            pool.submit(() -> {}).get(5, TimeUnit.SECONDS);
            runtime.timeoutScheduler().schedule(() -> {}, 1, TimeUnit.DAYS).cancel(false);
            Future<ScopeTermination> result = caller.submit(() -> {
                request.set("held");
                try {
                    return Terminal.BATCH.run(runtime.par(id), cancel, Duration.ZERO, () -> {
                        entered.countDown();
                        assertThat(Uninterruptibles.awaitUninterruptibly(release, 10, TimeUnit.SECONDS))
                                .isTrue();
                        exited.countDown();
                        return "late";
                    });
                } finally {
                    request.remove();
                    inheritedBeforeReturn.complete(false);
                }
            });
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(cancel.set(null)).isTrue();
            assertThat(inheritedBeforeReturn.get(5, TimeUnit.SECONDS))
                    .as("a diagnostic must not call application hooks on the terminal caller")
                    .isFalse();
            assertThat(result.get(5, TimeUnit.SECONDS).kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
            assertThat(exited.getCount()).isOne();
        } finally {
            release.countDown();
            caller.shutdownNow();
            pool.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lastCompletionReportsShutdownFailureWhileTheChannelIsOpen(boolean timerFails) throws Exception {
        ExecutorService service = mock(ScheduledExecutorService.class);
        SecurityException failure = new SecurityException("service");
        doThrow(failure).when(service).shutdown();
        SettableFuture<Void> last = SettableFuture.create();
        CompletableFuture<Throwable> seen = new CompletableFuture<>();
        Handler handler = mock(Handler.class);
        doAnswer(call -> {
                    LogRecord record = call.getArgument(0);
                    if (record.getMessage().contains("Runtime service shutdown failed")
                            && record.getThrown() == failure) {
                        seen.complete(record.getThrown());
                    }
                    return null;
                })
                .when(handler)
                .publish(any());
        LOG.addHandler(handler);
        try (ParRuntime runtime = ParRuntime.builder().build();
                AutoCloseable ignored = PreparedStates.replaceRuntimeService(
                        runtime, timerFails ? "timerService" : "timeoutActionPool", service)) {
            runtime.whileOpen(() -> {
                runtime.trackAdmission(last, ExecutionExitTracker.empty());
                return null;
            });
            runtime.close();
            assertThat(last.set(null)).isTrue();
            assertThat(runtime.awaitQuiescence(Duration.ZERO)).isFalse();
            assertThat(seen.get(3, TimeUnit.SECONDS)).isSameAs(failure);
        } finally {
            LOG.removeHandler(handler);
        }
    }

    /** The permit and an open delivery path must coexist at the decision to accept a warning. */
    @Test
    void retirementWhileBusyCannotReopenAWarningAfterTheHandlerReturns() throws Exception {
        AtomicBoolean stopped = new AtomicBoolean();
        AtomicInteger creations = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch checkedOrReturned = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        CompletableFuture<Thread> first = new CompletableFuture<>();
        CompletableFuture<Thread> launcher = new CompletableFuture<>();
        Announcements announcements = PreparedStates.countingAnnouncements(launcher, creations, () -> {
            boolean retired = stopped.get();
            if (first.isDone()) {
                checkedOrReturned.countDown();
                assertThat(Uninterruptibles.awaitUninterruptibly(resume, 10, TimeUnit.SECONDS))
                        .isTrue();
            }
            return retired;
        });
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            announcements.deliver(() -> {
                first.complete(Thread.currentThread());
                assertThat(Uninterruptibles.awaitUninterruptibly(release, 10, TimeUnit.SECONDS))
                        .isTrue();
            });
            Thread worker = first.get(5, TimeUnit.SECONDS);
            Future<?> overlapping = caller.submit(() -> {
                announcements.deliver(() -> {});
                checkedOrReturned.countDown();
            });
            // The caller either dropped the busy record or sampled an open path too early.
            assertThat(checkedOrReturned.await(5, TimeUnit.SECONDS)).isTrue();
            stopped.set(true);
            release.countDown();
            worker.join(5000);
            assertThat(worker.isAlive()).isFalse();
            resume.countDown();
            overlapping.get(5, TimeUnit.SECONDS);
            announcements.close();
            Thread dispatcher = launcher.get(5, TimeUnit.SECONDS);
            dispatcher.join(3000);
            assertThat(dispatcher.isAlive()).isFalse();
            assertThat(creations).hasValue(1);
        } finally {
            release.countDown();
            resume.countDown();
            caller.shutdownNow();
            announcements.close();
        }
    }

    @Test
    void blockedWarningsHaveBoundedConcurrencyAndLeaveDeadlinesFree() throws Exception {
        Handler handler = mock(Handler.class);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger deliveries = new AtomicInteger();
        AtomicBoolean handlerReturned = new AtomicBoolean();
        doAnswer(call -> {
                    LogRecord record = call.getArgument(0);
                    if (record.getMessage().contains("blocked-diagnostic")) {
                        deliveries.incrementAndGet();
                        entered.countDown();
                        boolean released = Uninterruptibles.awaitUninterruptibly(release, 10, TimeUnit.SECONDS);
                        handlerReturned.set(true);
                        assertThat(released).isTrue();
                    }
                    return null;
                })
                .when(handler)
                .publish(any());
        AtomicInteger children = new AtomicInteger();
        InheritableThreadLocal<String> countCreations = new InheritableThreadLocal<String>() {
            @Override
            protected String childValue(String value) {
                children.incrementAndGet();
                return value;
            }
        };
        LOG.addHandler(handler);
        try (ParRuntime runtime = ParRuntime.builder().build()) {
            countCreations.set("probe");
            runtime.warnCleanupTimeout("blocked-diagnostic", false, false);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < 8; i++) {
                runtime.warnCleanupTimeout("blocked-diagnostic", false, false);
            }
            countCreations.remove();
            CountDownLatch fired = new CountDownLatch(1);
            runtime.timeoutScheduler()
                    .schedule(fired::countDown, 0, TimeUnit.NANOSECONDS)
                    .get(5, TimeUnit.SECONDS);
            assertThat(fired.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(children).hasValue(0);
            assertThat(deliveries).hasValue(1);
            runtime.close();
            assertThat(runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
            assertThat(handlerReturned).isFalse();
        } finally {
            countCreations.remove();
            release.countDown();
            LOG.removeHandler(handler);
        }
    }

    @Test
    void diagnosticsCannotCarryRequestContextIntoLaterCallbacks() throws Exception {
        InheritableThreadLocal<String> request = new InheritableThreadLocal<>();
        TransmittableThreadLocal<String> ttl = new TransmittableThreadLocal<>();
        Handler handler = mock(Handler.class);
        BlockingQueue<Thread> deliveries = new LinkedBlockingQueue<>();
        List<String> contexts = new ArrayList<>();
        doAnswer(call -> {
                    LogRecord record = call.getArgument(0);
                    if (record.getMessage().contains("request-diagnostic")) {
                        contexts.add(request.get() + "/" + ttl.get());
                        deliveries.add(Thread.currentThread());
                    }
                    return null;
                })
                .when(handler)
                .publish(any());
        LOG.addHandler(handler);
        try (ParRuntime runtime = ParRuntime.builder().build()) {
            // Start the timer with no request values and without starting a deadline action worker.
            runtime.timeoutScheduler().schedule(() -> {}, 1, TimeUnit.DAYS).cancel(false);
            request.set("first");
            ttl.set("first");
            runtime.warnCleanupTimeout("request-diagnostic", false, false);
            Thread first = verifyNotNull(deliveries.poll(5, TimeUnit.SECONDS));
            assertThat(ttl.get()).isEqualTo("first");
            request.remove();
            ttl.remove();
            first.join(2000);
            CompletableFuture<String> deadline = new CompletableFuture<>();
            runtime.timeoutScheduler()
                    .schedule(
                            () -> {
                                deadline.complete(request.get() + "/" + ttl.get());
                            },
                            0,
                            TimeUnit.NANOSECONDS)
                    .get(5, TimeUnit.SECONDS);
            assertThat(deadline.get(5, TimeUnit.SECONDS)).isEqualTo("null/null");

            request.set("second");
            ttl.set("second");
            runtime.warnCleanupTimeout("request-diagnostic", false, false);
            Thread second = verifyNotNull(deliveries.poll(5, TimeUnit.SECONDS));
            assertThat(first.isAlive()).isFalse();
            assertThat(second).isNotSameAs(first);
            assertThat(first.isDaemon()).isTrue();
            assertThat(second.isDaemon()).isTrue();
            assertThat(second).isNotSameAs(Thread.currentThread());
            assertThat(contexts).containsExactly("null/null", "null/null");
            assertThat(ttl.get()).isEqualTo("second");
        } finally {
            request.remove();
            ttl.remove();
            LOG.removeHandler(handler);
        }
    }

    @Test
    void refusedWorkerCreationDoesNotBlockTheNextWarningOrReopenAfterClose() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        TransmittableThreadLocal<String> caller = new TransmittableThreadLocal<>();
        CompletableFuture<Thread> delivered = new CompletableFuture<>();
        ThreadFactory daemons = new ThreadFactoryBuilder().setDaemon(true).build();
        CountDownLatch refusal = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Thread> launcher = new CompletableFuture<>();
        ThreadFactory refusing = command -> {
            if (!launcher.isDone()) {
                Thread dispatcher = daemons.newThread(command);
                launcher.complete(dispatcher);
                return dispatcher;
            }
            if (attempts.incrementAndGet() == 1) {
                refusal.countDown();
                throw new SecurityException("worker refused");
            }
            return daemons.newThread(command);
        };
        try (ParRuntime runtime = ParRuntime.builder().build();
                Announcements channel = Announcements.isolated(refusing, runtime.timeoutScheduler()::isShutdown)) {
            caller.set("intact");
            channel.deliver(() -> delivered.completeExceptionally(new AssertionError("refused")));
            assertThat(refusal.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(caller.get()).isEqualTo("intact");
            // A retry can still overlap the first worker's startup failure.
            org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS).until(() -> {
                channel.deliver(() -> {
                    delivered.complete(Thread.currentThread());
                    assertThat(Uninterruptibles.awaitUninterruptibly(release, 10, TimeUnit.SECONDS))
                            .isTrue();
                });
                return delivered.isDone();
            });
            Thread worker = delivered.get(5, TimeUnit.SECONDS);
            assertThat(worker).isNotSameAs(Thread.currentThread());
            assertThat(worker.isDaemon()).isTrue();
            release.countDown();
            worker.join(2000);
            assertThat(worker.isAlive()).isFalse();
            runtime.close();
            channel.deliver(() -> {});
            channel.close();
            Thread dispatcher = launcher.get(5, TimeUnit.SECONDS);
            dispatcher.join(3000);
            assertThat(dispatcher.isAlive()).isFalse();
            assertThat(attempts).hasValue(2);
        } finally {
            release.countDown();
            caller.remove();
        }
    }

    /** Starting delivery, running the handler and retiring the launcher are independent. */
    @Test
    void launcherCreatesTheWorkerAwayFromRequestsAndRetiresWhileLogging() throws Exception {
        ThreadFactory daemons = new ThreadFactoryBuilder().setDaemon(true).build();
        BlockingQueue<Thread> parents = new LinkedBlockingQueue<>();
        BlockingQueue<Thread> created = new LinkedBlockingQueue<>();
        ThreadFactory recording = command -> {
            parents.add(Thread.currentThread());
            Thread child = daemons.newThread(command);
            created.add(child);
            return child;
        };
        CountDownLatch release = new CountDownLatch(1);
        InheritableThreadLocal<String> request = new InheritableThreadLocal<>();
        TransmittableThreadLocal<String> startup = new TransmittableThreadLocal<>();
        CompletableFuture<String> seen = new CompletableFuture<>();
        startup.set("composition");
        try (Announcements channel = Announcements.isolated(recording, () -> false)) {
            assertThat(startup.get()).isEqualTo("composition");
            assertThat(parents.remove()).isSameAs(Thread.currentThread());
            Thread launcher = created.remove();
            assertThat(launcher.isDaemon()).isTrue();
            assertThat(launcher.isAlive())
                    .as("an abandoned new thread would pin a daemon ThreadGroup")
                    .isTrue();
            request.set("request");
            channel.deliver(() -> {
                seen.complete(request.get() + "/" + startup.get());
                assertThat(Uninterruptibles.awaitUninterruptibly(release, 10, TimeUnit.SECONDS))
                        .isTrue();
            });
            assertThat(seen.get(5, TimeUnit.SECONDS)).isEqualTo("null/null");
            assertThat(parents.remove()).isSameAs(launcher);
            Thread handler = created.remove();
            assertThat(handler.isDaemon()).isTrue();
            assertThat(handler).isNotSameAs(launcher);
            channel.deliver(() -> {});
            channel.close();
            launcher.join(3000);
            assertThat(launcher.isAlive()).isFalse();
            assertThat(handler.isAlive()).isTrue();
            release.countDown();
            handler.join(3000);
            assertThat(handler.isAlive()).isFalse();
            channel.deliver(() -> {});
            assertThat(created).isEmpty();
        } finally {
            release.countDown();
            request.remove();
            startup.remove();
        }
    }

    /** The launcher belongs to the topology from construction until service shutdown. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void topologyRetiresTheLauncherEvenAfterAShutdownFailure(boolean fail) throws Exception {
        CompletableFuture<Thread> parent = new CompletableFuture<>();
        ThreadFactory daemons = new ThreadFactoryBuilder().setDaemon(true).build();
        ExecutorService actions = mock(ExecutorService.class);
        SecurityException denied = new SecurityException("actions");
        if (fail) {
            doThrow(denied).when(actions).shutdown();
        }
        try (Announcements delivery = Announcements.isolated(
                        command -> {
                            Thread launcher = daemons.newThread(command);
                            parent.complete(launcher);
                            return launcher;
                        },
                        () -> false);
                AutoCloseable selected = PreparedStates.useAnnouncements(delivery);
                ParRuntime runtime = ParRuntime.builder().build();
                AutoCloseable replacement =
                        PreparedStates.replaceRuntimeService(runtime, "timeoutActionPool", actions)) {
            Thread launcher = parent.get(3, TimeUnit.SECONDS);
            CountDownLatch sent = new CountDownLatch(1);
            delivery.deliver(sent::countDown);
            assertThat(sent.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(launcher.isAlive()).isTrue();
            if (fail) {
                assertThatThrownBy(runtime::close).isSameAs(denied);
            } else {
                runtime.close();
            }
            assertThat(runtime.awaitQuiescence(Duration.ZERO)).isEqualTo(!fail);
            launcher.join(2000);
            assertThat(launcher.isAlive()).isFalse();
        }
    }

    @Test
    void aRefusedRegistrationStillClosesTheLauncher() throws Exception {
        ThreadPoolExecutor invalid = new ThreadPoolExecutor(
                1, 1, 0, TimeUnit.NANOSECONDS, new LinkedBlockingQueue<>(), new ThreadPoolExecutor.DiscardPolicy());
        Announcements delivery = mock(Announcements.class);
        try (AutoCloseable selected = PreparedStates.useAnnouncements(delivery)) {
            assertThatThrownBy(() -> ParRuntime.builder()
                            .register(ParId.of("discard"), invalid)
                            .build())
                    .isInstanceOf(IllegalArgumentException.class);
            org.mockito.Mockito.verify(delivery).close();
        } finally {
            invalid.shutdownNow();
        }
    }

    @Test
    void refusedDiagnosticShutdownCannotPublishQuiescence() throws Exception {
        Announcements delivery = mock(Announcements.class);
        SecurityException failure = new SecurityException("diagnostics");
        doThrow(failure).when(delivery).close();
        try (AutoCloseable selected = PreparedStates.useAnnouncements(delivery);
                ParRuntime runtime = ParRuntime.builder().build()) {
            assertThatThrownBy(runtime::close).isSameAs(failure);
            assertThat(runtime.awaitQuiescence(Duration.ZERO)).isFalse();
            runtime.close();
            org.mockito.Mockito.verify(delivery).close();
        }
    }

    @Test
    void failedLauncherStartCannotRebuildTheThreadOnARequest() throws Exception {
        // A terminated thread cannot be started by any supported executor implementation.
        Thread used = new ThreadFactoryBuilder().setDaemon(true).build().newThread(() -> {});
        used.start();
        used.join(3000);
        assertThat(used.getState()).isEqualTo(Thread.State.TERMINATED);
        AtomicInteger created = new AtomicInteger();
        AtomicInteger deliveries = new AtomicInteger();
        ThreadFactory denied = command -> {
            created.incrementAndGet();
            return used;
        };
        try (Announcements channel = Announcements.isolated(denied, () -> false)) {
            assertThat(created).hasValue(1);
            channel.deliver(deliveries::incrementAndGet);
            channel.deliver(deliveries::incrementAndGet);
            assertThat(created).hasValue(1);
            assertThat(deliveries).hasValue(0);
        }
    }

    @Test
    void refusedLauncherNeverRetriesThreadCreationOnARequest() {
        AtomicInteger starts = new AtomicInteger();
        AtomicInteger deliveries = new AtomicInteger();
        ThreadFactory refused = command -> {
            starts.incrementAndGet();
            throw new SecurityException("launcher refused");
        };
        try (Announcements channel = Announcements.isolated(refused, () -> false)) {
            channel.deliver(deliveries::incrementAndGet);
            assertThat(starts).hasValue(1);
            assertThat(deliveries).hasValue(0);
        }
    }
}
