package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.google.common.util.concurrent.Uninterruptibles;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Exercise actual runtime workers, including the application code that thread creation can run. */
@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RuntimeAnnouncementsTest {
    private static final Logger LOG = Logger.getLogger(ParRuntime.class.getName());

    /** The permit and an open delivery path must coexist at the decision to accept a warning. */
    @Test
    void retirementWhileBusyCannotReopenAWarningAfterTheHandlerReturns() throws Exception {
        AtomicBoolean stopped = new AtomicBoolean();
        AtomicInteger creations = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch checkedOrReturned = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        CompletableFuture<Thread> first = new CompletableFuture<>();
        Announcements announcements = PreparedStates.countingAnnouncements(creations, () -> {
            boolean retired = stopped.get();
            if (first.isDone()) {
                checkedOrReturned.countDown();
                Uninterruptibles.awaitUninterruptibly(resume);
            }
            return retired;
        });
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            announcements.deliver(() -> {
                first.complete(Thread.currentThread());
                Uninterruptibles.awaitUninterruptibly(release);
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
            assertThat(creations).hasValue(1);
        } finally {
            release.countDown();
            resume.countDown();
            caller.shutdownNow();
        }
    }

    @Test
    void blockedWarningsHaveBoundedConcurrencyAndLeaveDeadlinesFree() throws Exception {
        Handler handler = mock(Handler.class);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger deliveries = new AtomicInteger();
        doAnswer(call -> {
                    LogRecord record = call.getArgument(0);
                    if (record.getMessage().contains("blocked-diagnostic")) {
                        deliveries.incrementAndGet();
                        entered.countDown();
                        Uninterruptibles.awaitUninterruptibly(release);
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
            assertThat(children.get()).isLessThanOrEqualTo(1);
            assertThat(deliveries).hasValue(1);
            runtime.close();
            assertThat(runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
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
            assertThat(contexts)
                    .hasSize(2)
                    .allSatisfy(context -> assertThat(context).endsWith("/null"));
            assertThat(contexts.get(1)).doesNotContain("first");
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
        InheritableThreadLocal<String> refusal = new InheritableThreadLocal<String>() {
            @Override
            protected String childValue(String value) {
                if (attempts.incrementAndGet() == 1) {
                    throw new SecurityException("worker refused");
                }
                return value;
            }
        };
        Handler handler = mock(Handler.class);
        CompletableFuture<Thread> delivered = new CompletableFuture<>();
        doAnswer(call -> {
                    LogRecord record = call.getArgument(0);
                    if (record.getMessage().contains("retried-diagnostic")) {
                        delivered.complete(Thread.currentThread());
                    }
                    return null;
                })
                .when(handler)
                .publish(any());
        LOG.addHandler(handler);
        try (ParRuntime runtime = ParRuntime.builder().build()) {
            refusal.set("probe");
            caller.set("intact");
            runtime.warnCleanupTimeout("refused-diagnostic", false, false);
            assertThat(caller.get()).isEqualTo("intact");
            runtime.warnCleanupTimeout("retried-diagnostic", true, false);
            Thread worker = delivered.get(5, TimeUnit.SECONDS);
            assertThat(worker).isNotSameAs(Thread.currentThread());
            assertThat(worker.isDaemon()).isTrue();
            worker.join(2000);
            runtime.close();
            runtime.warnCleanupTimeout("retired-diagnostic", true, false);
            assertThat(attempts).hasValue(2);
        } finally {
            caller.remove();
            refusal.remove();
            LOG.removeHandler(handler);
        }
    }
}
