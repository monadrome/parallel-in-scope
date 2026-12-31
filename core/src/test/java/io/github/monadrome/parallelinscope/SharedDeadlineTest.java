package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.ABORTED_BY_FAIL_FAST;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_CALLER;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.DEADLINE_EXCEEDED;
import static io.github.monadrome.parallelinscope.CancellationToken.State.CANCELLED;
import static io.github.monadrome.parallelinscope.CancellationToken.State.PROPAGATED_CANCELLED;
import static io.github.monadrome.parallelinscope.CancellationToken.State.RUNNING;
import static io.github.monadrome.parallelinscope.CancellationToken.State.TIMEOUT;
import static io.github.monadrome.parallelinscope.GroupScheduleFixture.*;
import static io.github.monadrome.parallelinscope.TerminationAssertions.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SharedDeadlineTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failedCloseStillRevokesBindingsOfSurvivingWorkers(boolean grouped) throws Exception {
        try (var fixture = new GroupScheduleFixture()) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var read = new FutureTask<String>(USER::get);
            var refusal = new AssertionError("interrupt refused");
            Supplier<String> running = () -> {
                entered.countDown();
                if (!Uninterruptibles.awaitUninterruptibly(release, 10, SECONDS)) {
                    throw new AssertionError("worker was not released");
                }
                read.run();
                return "finished";
            };
            AutoCloseable handle;
            if (grouped) {
                handle = fixture.runtime
                        .groupDraft("group", LIMIT)
                        .binding(USER, "live")
                        .revokeBindingsOnClose()
                        .closeGrace(Duration.ZERO)
                        .par(FIRST, fixture.queued, running::get)
                        .par(SECOND, fixture.queued, () -> acknowledgeExpiry(fixture))
                        .submitAll();
            } else {
                var options = BatchOptions.timeout("batch", LIMIT)
                        .binding(USER, "live")
                        .revokeBindingsOnClose()
                        .closeGrace(Duration.ZERO);
                handle = fixture.queued.submitBatch(
                        List.of(0, 1), i -> i == 0 ? running.get() : acknowledgeExpiry(fixture), options);
            }
            var worker = new Thread(fixture.commands.get(0)) {
                @Override
                public void interrupt() {
                    throw refusal;
                }
            };
            worker.start();
            try {
                assertTrue(entered.await(5, SECONDS));
                fixture.commands.get(1).run();
                assertSame(refusal, assertThrows(AssertionError.class, handle::close));
            } finally {
                release.countDown();
                worker.join(5000);
            }
            assertFalse(worker.isAlive());
            var failure = assertThrows(ExecutionException.class, () -> read.get(2, SECONDS));
            assertThat(failure.getCause())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("closed");
        }
    }

    @Test
    void rejectedSelfCloseDoesNotRevokeBindings() throws Exception {
        try (var fixture = new GroupScheduleFixture()) {
            var handle = new CompletableFuture<AutoCloseable>();
            var group = fixture.runtime
                    .groupDraft("group", LIMIT)
                    .binding(USER, "live")
                    .revokeBindingsOnClose()
                    .par(FIRST, fixture.queued, () -> {
                        assertThrows(IllegalStateException.class, handle.join()::close);
                        return USER.get();
                    })
                    .submitAll();
            handle.complete(group);
            fixture.commands.get(0).run();
            assertEquals("live", group.futureOf(FIRST).get(2, SECONDS));
            group.close();
        }
    }

    @ParameterizedTest
    @CsvSource({"FAIL_FAST, false", "FAIL_FAST, true", "AWAIT_ALL, false", "AWAIT_ALL, true"})
    void groupCloseDeliversAnAcknowledgedTimeoutBeforeTheAlarm(JoinPolicy policy, boolean zeroGrace) throws Exception {
        try (var fixture = new GroupScheduleFixture()) {
            var draft = fixture.runtime.groupDraft("group", LIMIT).joinPolicy(policy);
            if (zeroGrace) {
                draft = draft.closeGrace(Duration.ZERO);
            }
            var group = draft.par(FIRST, fixture.queued, () -> acknowledgeExpiry(fixture))
                    .par(SECOND, fixture.queued, () -> "queued")
                    .submitAll();
            fixture.commands.get(0).run();
            assertCancelled(group.futureOf(FIRST).termination(), DEADLINE_EXCEEDED);
            var sibling = group.futureOf(SECOND);
            assertFalse(sibling.isDone());

            group.close();

            assertTrue(sibling.isCancelled());
            assertCancelled(sibling.termination(), DEADLINE_EXCEEDED);
            assertTrue(group.convergenceFuture().isDone());
            assertEquals(0, fixture.clock.pendingHandles());
        }
    }

    @ParameterizedTest
    @CsvSource({"FAIL_FAST, false", "FAIL_FAST, true", "AWAIT_ALL, false", "AWAIT_ALL, true"})
    void batchCloseDeliversAnAcknowledgedTimeoutBeforeTheAlarm(JoinPolicy policy, boolean zeroGrace) throws Exception {
        try (var fixture = new GroupScheduleFixture()) {
            var options = BatchOptions.timeout("batch", LIMIT).joinPolicy(policy);
            if (zeroGrace) {
                options = options.closeGrace(Duration.ZERO);
            }
            var batch = fixture.queued.submitBatch(
                    List.of(0, 1), i -> i == 0 ? acknowledgeExpiry(fixture) : "queued", options);
            fixture.commands.get(0).run();
            assertCancelled(batch.results().get(0).termination(), DEADLINE_EXCEEDED);
            var sibling = batch.results().get(1);
            assertFalse(sibling.isDone());

            batch.close();

            assertTrue(sibling.isCancelled());
            assertCancelled(sibling.termination(), DEADLINE_EXCEEDED);
            assertEquals(0, fixture.clock.pendingHandles());
        }
    }

    @ParameterizedTest
    @CsvSource({"FAIL_FAST, false", "FAIL_FAST, true", "AWAIT_ALL, false", "AWAIT_ALL, true"})
    void closingAConvergedGroupDeliversItsConfirmedTimeoutToNestedWork(JoinPolicy policy, boolean zeroGrace)
            throws Exception {
        try (var fixture = new GroupScheduleFixture()) {
            var nested = new CompletableFuture<TaskBatch<String>>();
            var draft = fixture.runtime.groupDraft("outer", LIMIT).joinPolicy(policy);
            if (zeroGrace) {
                draft = draft.closeGrace(Duration.ZERO);
            }
            var group = draft.par(FIRST, fixture.queued, () -> {
                        nested.complete(fixture.queued.submitBatch(
                                List.of(0), i -> "queued", BatchOptions.inheritTimeout("nested")));
                        return acknowledgeExpiry(fixture);
                    })
                    .submitAll();
            fixture.commands.get(0).run();
            assertTrue(group.convergenceFuture().isDone());
            assertCancelled(group.futureOf(FIRST).termination(), DEADLINE_EXCEEDED);
            var child = nested.get(5, SECONDS).results().get(0);
            assertFalse(child.isDone());

            group.close();

            assertTrue(child.isCancelled());
            assertCancelled(child.termination(), DEADLINE_EXCEEDED);
            group.close();
            fixture.clock.advance(Duration.ZERO);
            assertEquals(0, fixture.clock.pendingHandles());
        }
    }

    @Test
    void closingASuccessfulGroupLeavesNestedWorkRunning() throws Exception {
        try (var fixture = new GroupScheduleFixture()) {
            var nested = new CompletableFuture<TaskBatch<String>>();
            var group = fixture.runtime
                    .groupDraft("outer", LIMIT)
                    .par(FIRST, fixture.queued, () -> {
                        nested.complete(fixture.queued.submitBatch(
                                List.of(0), i -> "ran", BatchOptions.inheritTimeout("nested")));
                        return "done";
                    })
                    .submitAll();
            fixture.commands.get(0).run();
            assertTrue(group.convergenceFuture().isDone());
            var child = nested.get(5, SECONDS).results().get(0);

            group.close();
            group.close();

            assertFalse(child.isDone());
            fixture.commands.get(1).run();
            assertEquals("ran", child.get(5, SECONDS));
            assertEquals(0, fixture.clock.pendingHandles());
        }
    }

    @Test
    void closingANestedBatchDeliversOnlyItsBranchOfAConfirmedTimeout() throws Exception {
        try (var fixture = new GroupScheduleFixture()) {
            var nested = new CompletableFuture<TaskBatch<String>>();
            var token = new AtomicReference<CancellationToken>();
            var outer = fixture.runtime
                    .groupDraft("outer", LIMIT)
                    .par(FIRST, fixture.queued, () -> {
                        nested.complete(fixture.queued.submitBatch(
                                List.of(0, 1),
                                i -> {
                                    token.set(currentToken());
                                    return acknowledgeExpiry(fixture);
                                },
                                BatchOptions.inheritTimeout("nested")));
                        return "done";
                    })
                    .par(SECOND, fixture.queued, () -> "outer sibling")
                    .submitAll();
            fixture.commands.get(0).run();
            var batch = nested.get(5, SECONDS);
            fixture.commands.get(2).run();
            CancellationToken child = verifyNotNull(token.get());
            assertEquals(PROPAGATED_CANCELLED, child.state());
            assertCancelled(batch.results().get(0).termination(), DEADLINE_EXCEEDED);
            var sibling = batch.results().get(1);
            assertFalse(sibling.isDone());

            var notifications = new ArrayList<CancellationToken.State>();
            child.addStateListener(state -> {
                notifications.add(state);
                batch.close();
            });

            batch.close();

            assertTrue(sibling.isCancelled());
            assertCancelled(sibling.termination(), DEADLINE_EXCEEDED);
            assertFalse(outer.futureOf(SECOND).isDone());
            fixture.clock.advance(Duration.ZERO);
            assertTrue(outer.futureOf(SECOND).isCancelled());
            assertThat(notifications).containsExactly(PROPAGATED_CANCELLED);
            assertEquals(0, fixture.clock.pendingHandles());
            outer.close();
        }
    }

    private static String acknowledgeExpiry(GroupScheduleFixture fixture) {
        fixture.clock.advanceWithoutFiring(LIMIT);
        Checkpoints.checkpoint();
        throw new AssertionError("the checkpoint missed the deadline");
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void successfulMemberRetiresItsShorterTimerBeforeAnInlineCombine(JoinPolicy policy) throws Exception {
        try (GroupScheduleFixture fixture = new GroupScheduleFixture()) {
            AtomicInteger pendingAtCombine = new AtomicInteger();
            TaskGroupResult<String> result = fixture.runtime
                    .group("group", Duration.ofSeconds(1))
                    .joinPolicy(policy)
                    .par(FIRST, fixture.direct, budget(30), () -> {
                        fixture.clock.advance(Duration.ofNanos(10));
                        return "ok";
                    })
                    .combineValues(END, fixture.direct, values -> {
                        pendingAtCombine.set(fixture.clock.pendingHandles());
                        fixture.clock.advance(Duration.ofNanos(30));
                        return values.valueOf(FIRST) + "!";
                    })
                    .runAll();

            assertThat(fixture.timers).containsExactly(1_000_000_000L, 30L);
            assertEquals(40L, fixture.clock.read());
            assertEquals("ok", result.resultOf(FIRST).valueOrThrow());
            assertScopeSucceeded(result.termination());
            assertEquals("ok!", result.terminalValueOrThrow());
            assertEquals(1, pendingAtCombine.get());
            assertEquals(0, fixture.clock.pendingHandles());
        }
    }

    @ParameterizedTest
    @CsvSource({"FAIL_FAST, false", "FAIL_FAST, true", "AWAIT_ALL, false", "AWAIT_ALL, true"})
    void failedTimerReleaseCannotLoseASuccessfulMember(JoinPolicy policy, boolean combine) throws Exception {
        try (GroupScheduleFixture fixture = new GroupScheduleFixture()) {
            ScheduledFuture<?> handle = mock(ScheduledFuture.class);
            when(handle.cancel(false)).thenThrow(new AssertionError("timer release"));
            doAnswer(call -> {
                        Runnable alarm = call.getArgument(0);
                        fixture.clock.scheduler().schedule(alarm, 30L, TimeUnit.NANOSECONDS);
                        return handle;
                    })
                    .when(fixture.runtime.timeoutScheduler())
                    .schedule(any(Runnable.class), eq(30L), eq(TimeUnit.NANOSECONDS));
            var draft = fixture.runtime
                    .groupDraft("group", LIMIT)
                    .joinPolicy(policy)
                    .par(FIRST, fixture.queued, budget(30), () -> "ok");
            try (TaskGroup<?> group = combine
                    ? draft.combineValues(END, fixture.direct, values -> {
                                fixture.clock.advance(Duration.ofNanos(30));
                                return values.valueOf(FIRST) + "!";
                            })
                            .submitAll()
                    : draft.submitAll()) {
                fixture.commands.get(0).run();
                verify(handle).cancel(false);
                assertTrue(group.convergenceFuture().isDone());
                TaskGroupResult<?> result = group.finish();
                assertScopeSucceeded(result.termination());
                assertEquals("ok", result.resultOf(FIRST).valueOrThrow());
                if (combine) {
                    assertEquals("ok!", result.terminalValueOrThrow());
                }
            }
        }
    }

    @Test
    void nestedBatchOrThrowAcknowledgesTheOuterTimeoutBeforeTheAlarmReachesSiblings() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        CompletableFuture<CancellationToken> listening = new CompletableFuture<>();
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger aborts = new AtomicInteger();
        AtomicInteger queuedEntries = new AtomicInteger();
        AtomicReference<TaskBatchResult<String>> inner = new AtomicReference<>();
        try (GroupScheduleFixture fixture = new GroupScheduleFixture();
                TaskGroup<Void> outer = fixture.runtime
                        .groupDraft("outer", LIMIT)
                        .par(FIRST, fixture.queued, () -> {
                            TaskBatchResult<String> batch = fixture.direct
                                    .batchInheriting("inner")
                                    .<String, String>map(List.of("item"), item -> {
                                        assertEquals(1, fixture.clock.pendingHandles());
                                        fixture.clock.advanceWithoutFiring(LIMIT);
                                        CancellationException signal =
                                                assertThrows(CancellationException.class, Checkpoints::checkpoint);
                                        CancellationToken token = currentToken();
                                        assertEquals(PROPAGATED_CANCELLED, token.state());
                                        assertEquals(
                                                PROPAGATED_CANCELLED,
                                                parent(token).state());
                                        assertEquals(
                                                TIMEOUT, parent(parent(token)).state());
                                        throw signal;
                                    })
                                    .runAll();
                            inner.set(batch);
                            batch.orThrow();
                            return "unexpected";
                        })
                        .par(SECOND, fixture.queued, () -> {
                            try (var ignored = Checkpoints.onCancellation(aborts::incrementAndGet)) {
                                listening.complete(currentToken());
                                assertTrue(Uninterruptibles.awaitUninterruptibly(release, 10, SECONDS));
                                return "late";
                            }
                        })
                        .par(SOURCE, fixture.queued, () -> {
                            queuedEntries.incrementAndGet();
                            return "queued";
                        })
                        .submitAll()) {
            Future<?> sibling = worker.submit(fixture.commands.get(1));
            CancellationToken listeningToken = listening.get(5, SECONDS);
            fixture.commands.get(0).run();
            TaskBatchResult<String> batch = verifyNotNull(inner.get());
            assertScopeCancelled(batch.termination(), DEADLINE_EXCEEDED);
            assertCancelled(batch.results().get(0).termination(), DEADLINE_EXCEEDED);
            assertCancelled(outer.findMember(FIRST.name()).orElseThrow().termination(), DEADLINE_EXCEEDED);
            assertEquals(RUNNING, listeningToken.state());
            assertEquals(0, aborts.get());
            assertFalse(outer.findMember(SOURCE.name()).orElseThrow().isDone());

            fixture.clock.advance(Duration.ZERO);
            assertTrue(outer.convergenceFuture().isDone());
            assertEquals(PROPAGATED_CANCELLED, listeningToken.state());
            assertEquals(1, aborts.get());
            release.countDown();
            sibling.get(5, SECONDS);
            fixture.commands.get(2).run();
            assertEquals(0, queuedEntries.get());
            TaskGroupResult<Void> result = outer.finish();
            assertScopeCancelled(result.termination(), DEADLINE_EXCEEDED);
            for (TaskKey<String> key : List.of(FIRST, SECOND, SOURCE)) {
                assertCancelled(result.resultOf(key).termination(), DEADLINE_EXCEEDED);
            }
            assertEquals(1, aborts.get());
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }

    @Test
    void exceptionRelayedAcrossBranchesIsAUserFailureUntilTheReceivingGroupAcceptsCancellation() throws Exception {
        CompletableFuture<CancellationException> data = new CompletableFuture<>();
        AtomicReference<TaskGroupResult<Void>> inner = new AtomicReference<>();
        SettableFuture<String> pending = SettableFuture.create();
        try (GroupScheduleFixture fixture = new GroupScheduleFixture();
                TaskGroup<Void> outer = fixture.runtime
                        .groupDraft("outer", LIMIT)
                        .par(FIRST, fixture.queued, () -> {
                            fixture.clock.advanceWithoutFiring(LIMIT);
                            CancellationException signal =
                                    assertThrows(CancellationException.class, Checkpoints::checkpoint);
                            data.complete(signal);
                            throw signal;
                        })
                        .par(SECOND, fixture.queued, () -> {
                            CancellationToken root = parent(currentToken());
                            try (TaskGroup<Void> receiver = fixture.runtime
                                    .groupDraftInheriting("receiver")
                                    .adopt(SOURCE, pending)
                                    .par(FIRST, fixture.direct, () -> {
                                        // Run the sender after the receiver passes its entry checkpoint.
                                        fixture.commands.get(0).run();
                                        assertEquals(TIMEOUT, root.state());
                                        assertEquals(
                                                RUNNING, parent(currentToken()).state());
                                        assertEquals(RUNNING, currentToken().state());
                                        throw data.get(5, SECONDS);
                                    })
                                    .submitAll()) {
                                assertTrue(receiver.convergenceFuture().isDone());
                                inner.set(receiver.finish());
                            }
                            return "handled";
                        })
                        .submitAll()) {
            fixture.commands.get(1).run();
            assertTrue(outer.convergenceFuture().isDone());
            TaskGroupResult<Void> receiver = verifyNotNull(inner.get());
            assertScopeFailed(receiver.termination(), FailureCause.Kind.USER_CODE_FAILURE);
            assertUserFailure(receiver.resultOf(FIRST).termination());
            assertSame(data.get(5, SECONDS), receiver.resultOf(FIRST).throwable());
            assertCancelled(receiver.resultOf(SOURCE).termination(), ABORTED_BY_FAIL_FAST);
            assertTrue(pending.isCancelled());
            assertScopeCancelled(outer.finish().termination(), DEADLINE_EXCEEDED);
            fixture.clock.advance(Duration.ZERO);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aReturnAfterAcknowledgementIsDiscardedOnlyIfAnAbortStarted(boolean abort) throws Exception {
        AtomicInteger early = new AtomicInteger();
        AtomicInteger late = new AtomicInteger();
        try (GroupScheduleFixture fixture = new GroupScheduleFixture()) {
            TaskGroupResult<Void> result = fixture.runtime
                    .group("reader", LIMIT)
                    .par(FIRST, fixture.direct, () -> {
                        try (var ignored = Checkpoints.onCancellation(early::incrementAndGet)) {
                            fixture.clock.advanceWithoutFiring(LIMIT);
                            assertThrows(CancellationException.class, Checkpoints::checkpoint);
                            if (abort) {
                                Checkpoints.onCancellation(late::incrementAndGet)
                                        .close();
                                assertEquals(1, late.get());
                            }
                            return "prefix";
                        }
                    })
                    .runAll();
            fixture.clock.advance(Duration.ZERO);
            assertEquals(0, early.get());
            assertEquals(abort ? 1 : 0, late.get());
            if (abort) {
                assertScopeCancelled(result.termination(), DEADLINE_EXCEEDED);
                assertCancelled(result.resultOf(FIRST).termination(), DEADLINE_EXCEEDED);
            } else {
                assertScopeSucceeded(result.termination());
                assertEquals("prefix", result.resultOf(FIRST).valueOrThrow());
            }
        }
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void confirmedTimeoutSkipsEvenARejectingCombineExecutor(JoinPolicy policy) throws Exception {
        try (GroupScheduleFixture fixture = new GroupScheduleFixture();
                TaskGroup<String> group = fixture.runtime
                        .groupDraft("long", LIMIT)
                        .joinPolicy(policy)
                        .par(FIRST, fixture.queued, budget(30), () -> {
                            fixture.clock.advanceWithoutFiring(Duration.ofNanos(30));
                            assertThrows(CancellationException.class, Checkpoints::checkpoint);
                            assertEquals(TIMEOUT, parent(currentToken()).state());
                            return "ok";
                        })
                        .combineValues(END, fixture.reject, values -> values.valueOf(FIRST))
                        .submitAll()) {
            fixture.commands.get(0).run();
            var handoffs = List.copyOf(fixture.handoffs);
            boolean settledBeforeDelivery = group.terminalFuture().orElseThrow().isDone();
            fixture.clock.advance(Duration.ZERO);
            assertTrue(group.convergenceFuture().isDone());
            var result = group.finish();
            assertAll(
                    () -> assertThat(handoffs).containsExactly(QUEUE),
                    () -> assertFalse(settledBeforeDelivery),
                    () -> assertEquals("ok", result.resultOf(FIRST).valueOrThrow()),
                    () -> assertCancelled(result.resultOf(END).termination(), DEADLINE_EXCEEDED),
                    () -> assertScopeCancelled(result.termination(), DEADLINE_EXCEEDED));
        }
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void terminalTimeoutStopsHandoffBeforeItReachesTheGroup(JoinPolicy policy) throws Exception {
        CountDownLatch committed = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Boolean> resumed = new CompletableFuture<>();
        ExecutorService timer = Executors.newSingleThreadExecutor();
        try (GroupScheduleFixture fixture = new GroupScheduleFixture();
                TaskGroup<String> group = fixture.runtime
                        .groupDraft("long", LIMIT)
                        .joinPolicy(policy)
                        .par(FIRST, fixture.queued, () -> "ok")
                        .combineValues(END, fixture.reject, budget(30), values -> values.valueOf(FIRST))
                        .submitAll()) {
            var terminal = group.terminalFuture().orElseThrow();
            var token = PreparedStates.taskToken(terminal);
            TokenPublicationGate.pauseAfterCommit(TIMEOUT, token, committed, release, resumed);
            var firing = timer.submit(() -> fixture.clock.advance(Duration.ofNanos(30)));
            try {
                assertTrue(committed.await(5, SECONDS));
                assertEquals(TIMEOUT, token.state());
                assertEquals(RUNNING, parent(token).state());
                fixture.commands.get(0).run();
                assertThat(fixture.handoffs).containsExactly(QUEUE);
                assertFalse(terminal.isDone());
            } finally {
                release.countDown();
                firing.get(5, SECONDS);
            }
            assertTrue(resumed.get(5, SECONDS));
            assertTrue(group.convergenceFuture().isDone());
            var result = group.finish();
            assertEquals("ok", result.resultOf(FIRST).valueOrThrow());
            assertCancelled(result.resultOf(END).termination(), DEADLINE_EXCEEDED);
            assertScopeCancelled(result.termination(), DEADLINE_EXCEEDED);
        } finally {
            release.countDown();
            timer.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unsuccessfulSettlementBeatsTheShortAlarmBeforeTheSingletonJoin(boolean cancel) throws Exception {
        var business = new IllegalStateException("business failure");
        var pending = new AtomicInteger(-1);
        try (GroupScheduleFixture fixture = new GroupScheduleFixture();
                TaskGroup<?> group = PreparedStates.beforeMemberJoin(
                        fixture,
                        () -> {
                            throw business;
                        },
                        () -> {
                            pending.set(fixture.clock.pendingHandles());
                            fixture.clock.advance(Duration.ofNanos(30));
                        })) {
            assertEquals(2, fixture.clock.pendingHandles());
            if (cancel) {
                assertTrue(group.futureOf(FIRST).cancel(false));
            } else {
                fixture.commands.get(0).run();
            }
            assertFalse(group.futureOf(SECOND).isDone(), "the retired alarm cancelled the sibling");
            assertEquals(1, pending.get());
            fixture.commands.get(1).run();
            assertTrue(group.convergenceFuture().isDone());
            var result = group.finish();
            assertEquals("healthy", result.resultOf(SECOND).valueOrThrow());
            if (cancel) {
                assertCancelled(result.resultOf(FIRST).termination(), CANCELLED_BY_CALLER);
                assertScopeCancelled(result.termination(), CancellationReason.Kind.CANCELLED_BY_MEMBER);
            } else {
                assertUserFailure(result.resultOf(FIRST).termination());
                assertSame(business, result.termination().failure());
            }
            assertEquals(0, fixture.clock.pendingHandles());
        }
    }

    @ParameterizedTest
    @CsvSource({
        "FAIL_FAST, SUCCESS", "FAIL_FAST, CANCELLED", "FAIL_FAST, FAILED",
        "AWAIT_ALL, SUCCESS", "AWAIT_ALL, CANCELLED", "AWAIT_ALL, FAILED"
    })
    void settlementReportsAPausedMemberTimeoutBeforeTheJoin(JoinPolicy policy, TaskTermination.Kind outcome)
            throws Exception {
        CountDownLatch committed = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Boolean> resumed = new CompletableFuture<>();
        ExecutorService timer = Executors.newSingleThreadExecutor();
        AtomicReference<Future<?>> firing = new AtomicReference<>();
        AtomicReference<CancellationToken> groupToken = new AtomicReference<>();
        AtomicInteger combined = new AtomicInteger();
        IllegalStateException businessFailure = new IllegalStateException("business failure");
        try (GroupScheduleFixture fixture = new GroupScheduleFixture();
                TaskGroup<String> group = fixture.runtime
                        .groupDraft("long", LIMIT)
                        .joinPolicy(policy)
                        .par(FIRST, fixture.queued, budget(30), () -> {
                            CancellationToken member = currentToken();
                            groupToken.set(parent(member));
                            TokenPublicationGate.pauseAfterCommit(TIMEOUT, member, committed, release, resumed);
                            firing.set(timer.submit(() -> fixture.clock.advance(Duration.ofNanos(30))));
                            assertTrue(committed.await(5, SECONDS));
                            assertEquals(TIMEOUT, member.state());
                            assertEquals(RUNNING, parent(member).state());
                            if (outcome == TaskTermination.Kind.CANCELLED) {
                                throw new CancellationException("member stopped");
                            }
                            if (outcome == TaskTermination.Kind.FAILED) {
                                throw businessFailure;
                            }
                            return "ok";
                        })
                        .combineValues(END, fixture.direct, values -> {
                            combined.incrementAndGet();
                            return values.valueOf(FIRST);
                        })
                        .submitAll()) {
            fixture.commands.get(0).run();
            assertFalse(resumed.isDone());
            assertEquals(TIMEOUT, verifyNotNull(groupToken.get()).state());
            assertEquals(0, combined.get());
            assertThat(fixture.handoffs).containsExactly(QUEUE);
            release.countDown();
            verifyNotNull(firing.get()).get(5, SECONDS);
            assertTrue(resumed.get(5, SECONDS));
            assertTrue(group.convergenceFuture().isDone());
            TaskGroupResult<String> result = group.finish();
            if (outcome == TaskTermination.Kind.SUCCESS) {
                assertEquals("ok", result.resultOf(FIRST).valueOrThrow());
            } else if (outcome == TaskTermination.Kind.CANCELLED) {
                assertCancelled(result.resultOf(FIRST).termination(), DEADLINE_EXCEEDED);
            } else {
                assertUserFailure(result.resultOf(FIRST).termination());
            }
            assertCancelled(result.resultOf(END).termination(), DEADLINE_EXCEEDED);
            if (outcome == TaskTermination.Kind.FAILED) {
                assertScopeFailed(result.termination(), FailureCause.Kind.USER_CODE_FAILURE);
                assertSame(businessFailure, result.termination().failure());
            } else {
                assertScopeCancelled(result.termination(), DEADLINE_EXCEEDED);
            }
        } finally {
            release.countDown();
            timer.shutdownNow();
        }
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void checkpointCompletesThePausedShorterMemberReportBeforeResponding(JoinPolicy policy) throws Exception {
        CountDownLatch committed = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Boolean> resumed = new CompletableFuture<>();
        ExecutorService timer = Executors.newSingleThreadExecutor();
        AtomicReference<Future<?>> firing = new AtomicReference<>();
        SettableFuture<String> pending = SettableFuture.create();
        try (GroupScheduleFixture fixture = new GroupScheduleFixture();
                TaskGroup<Void> group = fixture.runtime
                        .groupDraft("long", LIMIT)
                        .joinPolicy(policy)
                        .adopt(SOURCE, pending)
                        .par(FIRST, fixture.queued, budget(30), () -> {
                            CancellationToken member = currentToken();
                            TokenPublicationGate.pauseAfterCommit(TIMEOUT, member, committed, release, resumed);
                            firing.set(timer.submit(() -> fixture.clock.advance(Duration.ofNanos(30))));
                            assertTrue(committed.await(5, SECONDS));
                            assertEquals(TIMEOUT, member.state());
                            assertEquals(RUNNING, parent(member).state());
                            CancellationException signal =
                                    assertThrows(CancellationException.class, Checkpoints::checkpoint);
                            assertEquals(TIMEOUT, parent(member).state());
                            assertEquals(Duration.ofNanos(70), parent(member).remaining());
                            throw signal;
                        })
                        .submitAll()) {
            fixture.commands.get(0).run();
            assertCancelled(group.findMember(FIRST.name()).orElseThrow().termination(), DEADLINE_EXCEEDED);
            assertFalse(resumed.isDone());
            assertFalse(pending.isDone());
            release.countDown();
            verifyNotNull(firing.get()).get(5, SECONDS);
            assertTrue(resumed.get(5, SECONDS));
            assertTrue(pending.isCancelled());
            assertTrue(group.convergenceFuture().isDone());
            TaskGroupResult<Void> result = group.finish();
            assertScopeCancelled(result.termination(), DEADLINE_EXCEEDED);
            assertCancelled(result.resultOf(SOURCE).termination(), DEADLINE_EXCEEDED);
        } finally {
            release.countDown();
            timer.shutdownNow();
        }
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void requestCancellationAbortsTheTimedOutMemberBeforeInterruptingIt(JoinPolicy policy) throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CompletableFuture<CancellationToken> listening = new CompletableFuture<>();
        CountDownLatch releaseTask = new CountDownLatch(1);
        CountDownLatch committed = new CountDownLatch(1);
        CountDownLatch releaseTimer = new CountDownLatch(1);
        CompletableFuture<Boolean> resumed = new CompletableFuture<>();
        AtomicInteger aborts = new AtomicInteger();
        AtomicInteger abortsAtInterrupt = new AtomicInteger(-1);
        SettableFuture<Void> request = SettableFuture.create();
        SettableFuture<String> pending = SettableFuture.create();
        try (GroupScheduleFixture fixture = new GroupScheduleFixture();
                TaskGroup<Void> group = fixture.runtime
                        .groupDraft("long", LIMIT)
                        .joinPolicy(policy)
                        .cancelOn(request)
                        .adopt(SOURCE, pending)
                        .par(FIRST, fixture.queued, budget(30), () -> {
                            try (var ignored = Checkpoints.onCancellation(aborts::incrementAndGet)) {
                                listening.complete(currentToken());
                                assertTrue(releaseTask.await(10, SECONDS));
                                return "unexpected";
                            } catch (InterruptedException interrupted) {
                                abortsAtInterrupt.set(aborts.get());
                                throw interrupted;
                            }
                        })
                        .submitAll()) {
            Future<?> execution = workers.submit(fixture.commands.get(0));
            CancellationToken member = listening.get(5, SECONDS);
            TokenPublicationGate.pauseAfterCommit(TIMEOUT, member, committed, releaseTimer, resumed);
            Future<?> firing = workers.submit(() -> fixture.clock.advance(Duration.ofNanos(30)));
            assertTrue(committed.await(5, SECONDS));
            assertEquals(TIMEOUT, member.state());
            assertEquals(RUNNING, parent(member).state());
            assertEquals(0, aborts.get());

            assertTrue(request.set(null));
            assertEquals(CANCELLED, parent(member).state());
            // Let interruption close the registration before the timer can resume and mask a lost abort.
            execution.get(5, SECONDS);
            assertFalse(resumed.isDone());
            releaseTimer.countDown();
            firing.get(5, SECONDS);
            assertTrue(resumed.get(5, SECONDS));
            assertEquals(1, abortsAtInterrupt.get());
            assertEquals(1, aborts.get());
            assertTrue(pending.isCancelled());
            assertTrue(group.convergenceFuture().isDone());
            TaskGroupResult<Void> result = group.finish();
            assertScopeCancelled(result.termination(), CANCELLED_BY_CALLER);
            assertCancelled(result.resultOf(FIRST).termination(), DEADLINE_EXCEEDED);
            assertCancelled(result.resultOf(SOURCE).termination(), CANCELLED_BY_PARENT_SCOPE);
        } finally {
            releaseTimer.countDown();
            releaseTask.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void losingFailFastWaitsForLiveAbortsBeforeCancellingTheSibling() {
        PreparedStates.TokenPair tokens = PreparedStates.parentChild();
        SettableFuture<String> first = SettableFuture.create();
        SettableFuture<String> sibling = SettableFuture.create();
        ScopeJoin.bind(
                tokens.child(), List.of(first, sibling), Futures.immediateVoidFuture(), new ManualClock().scheduler());

        CancellationHooks outerHooks = new CancellationHooks(tokens.parent(), "outer");
        CancellationHooks siblingHooks = new CancellationHooks(tokens.child(), "sibling");
        List<String> events = new ArrayList<>();
        AtomicReference<CancellationToken.State> atCheckpoint = new AtomicReference<>();
        outerHooks.addAbort(() -> {
            atCheckpoint.set(tokens.child().state());
            first.setException(new CancellationException("checkpoint"));
            events.add("outer abort");
        });
        siblingHooks.addAbort(() -> events.add("sibling abort"));
        sibling.addListener(
                () -> {
                    events.add("sibling cancelled");
                    // Model immediate execution exit, which disarms any abort still waiting for delivery.
                    siblingHooks.close();
                },
                directExecutor());

        tokens.parent().cancel();

        assertEquals(PROPAGATED_CANCELLED, atCheckpoint.get());
        assertTrue(first.isDone());
        assertFalse(first.isCancelled());
        assertTrue(sibling.isCancelled());
        assertThat(events)
                .containsExactlyInAnyOrder("outer abort", "sibling abort", "sibling cancelled")
                .endsWith("sibling cancelled");
    }

    private static CancellationToken currentToken() {
        return verifyNotNull(TaskExecutionContext.current()).multiTaskContext().cancellationToken();
    }

    private static CancellationToken parent(CancellationToken token) {
        return verifyNotNull(token.cancellationParent());
    }
}
