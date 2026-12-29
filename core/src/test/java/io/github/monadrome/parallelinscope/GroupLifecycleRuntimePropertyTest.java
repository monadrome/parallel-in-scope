package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.*;

import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Properties of {@code design/task-group-lifecycle.md}. */
class GroupLifecycleRuntimePropertyTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failingValueListenersAndLateObserversSeeTheSameCommittedOutcome(boolean early) throws Exception {
        try (GroupSettlementFixture fixture = new GroupSettlementFixture()) {
            for (GroupSettlementFixture.Event event : GroupSettlementFixture.Event.values()) {
                SettableFuture<Object> source = SettableFuture.create();
                RuntimeException business = new IllegalArgumentException("business");
                AtomicInteger callbacks = new AtomicInteger();
                try (TaskGroup<Void> group = fixture.runtime
                        .groupDraft("views", GroupSettlementFixture.LIMIT)
                        .adopt(GroupSettlementFixture.KEYS.get(0), source)
                        .submitAll()) {
                    if (early) {
                        group.valuesFuture()
                                .addListener(
                                        () -> {
                                            callbacks.incrementAndGet();
                                            throw new AssertionError("listener");
                                        },
                                        MoreExecutors.directExecutor());
                    }
                    switch (event) {
                        case CANCEL:
                            assertTrue(source.cancel(false));
                            break;
                        case FAILURE:
                            assertTrue(source.setException(business));
                            break;
                        case SUCCESS:
                            assertTrue(source.set(GroupSettlementFixture.KEYS));
                            break;
                    }
                    TaskGroupReport report = group.convergenceFuture().get(2, TimeUnit.SECONDS);
                    TaskExitObservation<TaskGroupReport> summary =
                            group.convergenceFuture().completionFuture().get(2, TimeUnit.SECONDS);
                    assertEquals(early ? 1 : 0, callbacks.get(), event.name());
                    assertSame(report, summary.result());
                    assertEquals(report.startTimeNanos(), summary.startTimeNanos());
                    assertEquals(report.endTimeNanos(), summary.endTimeNanos());
                    assertEquals(report.groupId(), summary.groupId());
                    ListenableFuture<GroupValues> values = group.valuesFuture();
                    if (event == GroupSettlementFixture.Event.SUCCESS) {
                        assertTrue(report.termination().successful());
                        assertSame(
                                GroupSettlementFixture.KEYS,
                                values.get(2, TimeUnit.SECONDS).valueAt(0));
                    } else if (event == GroupSettlementFixture.Event.CANCEL) {
                        assertTrue(values.isCancelled());
                        assertEquals(
                                CancellationReason.Kind.CANCELLED_BY_MEMBER,
                                verifyNotNull(report.termination().cancellationReason())
                                        .kind());
                    } else {
                        assertSame(business, report.termination().failure());
                        assertSame(
                                business,
                                assertThrows(ExecutionException.class, () -> values.get(2, TimeUnit.SECONDS))
                                        .getCause());
                    }
                }
            }
        }
    }

    @Timeout(20)
    @Test
    void closeSeparatesCapturedWorkFromNewSubmissions() throws Exception {
        try (RuntimeAdmissionFixture fixture = new RuntimeAdmissionFixture()) {
            for (int repeats : new int[] {1, 2, 5}) {
                for (int size : new int[] {1, 2, 4}) {
                    List<Runnable> commands = new ArrayList<>();
                    List<Integer> executed = new ArrayList<>();
                    ExecutorService queue = new ForwardingExecutorService() {
                        @Override
                        protected ExecutorService delegate() {
                            return fixture.direct;
                        }

                        @Override
                        public void execute(Runnable task) {
                            commands.add(task);
                        }
                    };
                    try (var runtime = ParRuntime.builder()
                            .register(RuntimeAdmissionFixture.FIRST, queue)
                            .build()) {
                        var par = runtime.par(RuntimeAdmissionFixture.FIRST);
                        var options = TaskOptions.timeout(Duration.ofMinutes(1));
                        List<TaskFuture<Boolean>> accepted = new ArrayList<>();
                        for (int i = 1; i <= size; i++) {
                            int position = i;
                            accepted.add(par.submit("accepted", () -> executed.add(position), options));
                        }
                        assertThat(commands).hasSize(size);
                        for (int i = 0; i < repeats; i++) runtime.close();
                        assertThatIllegalStateException()
                                .isThrownBy(() -> par.submit("late", () -> executed.add(-1), options));
                        assertThat(commands).hasSize(size);
                        List<Integer> expected = new ArrayList<>();
                        for (int index = size - 1; index >= 0; index--) {
                            assertThat(runtime.awaitQuiescence(Duration.ZERO)).isFalse();
                            assertThat(accepted.get(index).isDone()).isFalse();
                            commands.get(index).run();
                            expected.add(index + 1);
                            assertThat(Futures.getDone(accepted.get(index))).isTrue();
                            assertThat(executed)
                                    .as("size=%s closes=%s", size, repeats)
                                    .containsExactlyElementsOf(expected);
                        }
                        assertThat(runtime.awaitQuiescence(Duration.ofSeconds(2)))
                                .isTrue();
                        assertThat(queue.isShutdown()).isFalse();
                    }
                }
            }
        }
    }

    @Timeout(20)
    @Test
    void snapshotsCountOutstandingSignalsIndependentlyOfLogicalSettlement() throws Exception {
        for (int size : new int[] {1, 2, 4}) {
            for (boolean exitFirst : List.of(false, true)) {
                try (var runtime = ParRuntime.builder().build()) {
                    List<SettableFuture<Object>> results = new ArrayList<>();
                    List<ExecutionExitTracker> exits = new ArrayList<>();
                    for (int i = 0; i < size; i++) {
                        results.add(SettableFuture.create());
                        exits.add(ExecutionExitTracker.create(1));
                        int index = i;
                        runtime.whileOpen(() -> {
                            assertThat(runtime.snapshot().activeAdmissions()).isOne();
                            runtime.trackAdmission(results.get(index), exits.get(index));
                            return index;
                        });
                    }
                    var open = runtime.snapshot();
                    runtime.close();
                    for (int i = 0; i < size; i++) {
                        if (exitFirst) exits.get(i).release();
                        else results.get(i).cancel(false);
                        var midway = runtime.snapshot();
                        assertThat(midway.activeAdmissions()).isZero();
                        assertThat(midway.closed()).isTrue();
                        assertThat(midway.undrainedBatches()).isEqualTo(size - i - (exitFirst ? 0 : 1));
                        assertThat(midway.unexitedExecutionSignals()).isEqualTo(size - i - (exitFirst ? 1 : 0));
                        assertThat(runtime.awaitQuiescence(Duration.ZERO)).isFalse();
                        if (exitFirst) results.get(i).set(null);
                        else exits.get(i).release();
                    }
                    assertThat(runtime.awaitQuiescence(Duration.ZERO)).isTrue();
                    assertThat(open.closed()).isFalse();
                    assertThat(open.undrainedBatches()).isEqualTo(size);
                    assertThat(open.unexitedExecutionSignals()).isEqualTo(size);
                }
            }
        }
    }

    @Timeout(20)
    @Test
    @SuppressWarnings("NullAway") // Null must be rejected before consuming the interrupt.
    void quiescenceChecksTheArgumentThenTheCallerThenTheRuntime() throws Exception {
        try (var runtime = ParRuntime.builder().build()) {
            for (boolean closed : List.of(false, true)) {
                if (closed) runtime.close();
                for (Duration timeout :
                        List.of(Duration.ZERO, Duration.ofNanos(-1), Duration.ofSeconds(Long.MIN_VALUE))) {
                    assertThat(runtime.awaitQuiescence(timeout)).isEqualTo(closed);
                    // Only setting this caller's flag can check which operation consumes it.
                    Thread.currentThread().interrupt();
                    try {
                        assertThatNullPointerException().isThrownBy(() -> runtime.awaitQuiescence(null));
                        assertThat(Thread.currentThread().isInterrupted()).isTrue();
                        assertThatThrownBy(() -> runtime.awaitQuiescence(timeout))
                                .isInstanceOf(InterruptedException.class);
                        assertThat(Thread.currentThread().isInterrupted()).isFalse();
                    } finally {
                        Thread.interrupted();
                    }
                }
            }
        }
    }
}
