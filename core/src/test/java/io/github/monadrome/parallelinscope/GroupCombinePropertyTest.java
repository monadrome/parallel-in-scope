package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.junit.jupiter.api.Assertions.*;

import com.google.common.util.concurrent.Futures;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Properties of {@code design/task-group-terminal-combine.md}. */
class GroupCombinePropertyTest {
    enum Outcome {
        SUCCESS,
        FAILURE,
        REJECT,
        CANCEL
    }

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @EnumSource(Outcome.class)
    void bothCombineNamesAndOmittedOptionsHaveTheSameGateAndDeadline(Outcome outcome) {
        try (GroupScheduleFixture fixture = new GroupScheduleFixture()) {
            for (boolean alias : new boolean[] {true, false}) {
                for (boolean explicit : new boolean[] {true, false}) {
                    String scenario = outcome + " alias=" + alias + " explicit=" + explicit;
                    GroupStart start = fixture.runtime
                            .group("alias", GroupScheduleFixture.LIMIT)
                            .binding(GroupScheduleFixture.USER, "group");
                    if (outcome == Outcome.CANCEL) {
                        start.cancelOn(Futures.immediateVoidFuture());
                    }
                    IllegalStateException failure = new IllegalStateException("member failed");
                    GroupStep step = start.par(GroupScheduleFixture.FIRST, fixture.direct, () -> {
                        if (outcome == Outcome.FAILURE) {
                            throw failure;
                        }
                        return null;
                    });
                    AtomicInteger entered = new AtomicInteger();
                    Combiner<GroupValues, String> body = values -> {
                        entered.incrementAndGet();
                        assertNull(values.valueOf(GroupScheduleFixture.FIRST));
                        assertEquals(
                                100L,
                                verifyNotNull(TaskExecutionContext.current())
                                        .multiTaskContext()
                                        .deadlineNanos());
                        return GroupScheduleFixture.USER.get();
                    };
                    Par target = outcome == Outcome.REJECT ? fixture.reject : fixture.direct;
                    TaskOptions options = TaskOptions.inheritTimeout();
                    CombinedGroupStep<String> combined = alias
                            ? explicit
                                    ? step.combineValues(GroupScheduleFixture.END, target, options, body)
                                    : step.combineValues(GroupScheduleFixture.END, target, body)
                            : explicit
                                    ? step.combine(GroupScheduleFixture.END, target, options, body)
                                    : step.combine(GroupScheduleFixture.END, target, body);
                    TaskGroupResult<String> result = combined.runAll();
                    assertEquals(outcome == Outcome.SUCCESS ? 1 : 0, entered.get(), scenario);
                    switch (outcome) {
                        case SUCCESS:
                            assertEquals("group", result.terminalValueOrThrow(), scenario);
                            assertEquals(
                                    List.of(GroupScheduleFixture.DIRECT, GroupScheduleFixture.DIRECT),
                                    fixture.handoffs,
                                    scenario);
                            break;
                        case FAILURE:
                            assertSame(
                                    failure,
                                    result.resultOf(GroupScheduleFixture.FIRST).throwable(),
                                    scenario);
                            assertEquals(
                                    CancellationReason.Kind.ABORTED_BY_FAIL_FAST,
                                    verifyNotNull(result.resultOf(GroupScheduleFixture.END)
                                                    .cancellationReason())
                                            .kind(),
                                    scenario);
                            assertEquals(List.of(GroupScheduleFixture.DIRECT), fixture.handoffs, scenario);
                            break;
                        case REJECT:
                            assertEquals(
                                    FailureCause.Kind.SUBMISSION_REJECTED,
                                    verifyNotNull(result.resultOf(GroupScheduleFixture.END)
                                                    .failureCause())
                                            .kind(),
                                    scenario);
                            assertEquals(GroupScheduleFixture.END.name(), result.failedTaskName(), scenario);
                            assertEquals(
                                    List.of(GroupScheduleFixture.DIRECT, GroupScheduleFixture.REJECT),
                                    fixture.handoffs,
                                    scenario);
                            break;
                        case CANCEL:
                            assertEquals(
                                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                                    verifyNotNull(result.resultOf(GroupScheduleFixture.END)
                                                    .cancellationReason())
                                            .kind(),
                                    scenario);
                            assertTrue(fixture.handoffs.isEmpty(), scenario);
                            break;
                    }
                    fixture.handoffs.clear();
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlySynchronousExecutionOnTheSubmittingThreadViolatesAnInlineGuard(boolean guarded) throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            for (String timing : List.of("inline", "deferred", "worker")) {
                AtomicInteger calls = new AtomicInteger();
                PreparedTaskFixture prepared = new PreparedTaskFixture(calls::incrementAndGet);
                if (guarded) prepared.command.forbidInlineExecution();
                Queue<Runnable> queue = new ArrayDeque<>();
                if (timing.equals("inline")) prepared.command.submitPrepared(Runnable::run);
                else if (timing.equals("deferred")) {
                    prepared.command.submitPrepared(queue::add);
                    queue.remove().run();
                } else {
                    prepared.command.submitPrepared(command -> {
                        try {
                            worker.submit(command).get(5, TimeUnit.SECONDS);
                        } catch (Exception failure) {
                            throw new AssertionError(failure);
                        }
                    });
                }
                boolean rejected = guarded && timing.equals("inline");
                assertEquals(rejected ? 0 : 1, calls.get(), timing);
                assertTrue(prepared.record.terminal().isDone(), timing);
                if (rejected) {
                    assertTrue(
                            verifyNotNull(verifyNotNull(prepared.task.termination())
                                            .failureCause())
                                    .submissionRejected(),
                            timing);
                    assertInstanceOf(
                            RejectedExecutionException.class,
                            verifyNotNull(prepared.task.failure()).getCause(),
                            timing);
                } else assertEquals(1, Futures.getDone(prepared.task), timing);
            }
        } finally {
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
