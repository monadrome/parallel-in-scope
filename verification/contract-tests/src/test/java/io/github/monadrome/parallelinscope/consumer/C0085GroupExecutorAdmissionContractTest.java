package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.ExecutorDependencyReport;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0085")
class C0085GroupExecutorAdmissionContractTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    // CONTRACT-TDD-002
    @Test
    void groupAdmissionPublishesWholeTargetSetAndRetainsItAfterFailure() throws Exception {
        ParId callerId = ParId.of("caller");
        ParId failedId = ParId.of("failed");
        ParId successfulId = ParId.of("successful");
        ParId combineId = ParId.of("combine");
        ParId producerId = ParId.of("producer");

        ExecutorService caller = MoreExecutors.newDirectExecutorService();
        ExecutorService failedExecutor = Executors.newSingleThreadExecutor();
        ExecutorService successfulExecutor = Executors.newSingleThreadExecutor();
        ExecutorService combineExecutor = MoreExecutors.newDirectExecutorService();
        ExecutorService producerExecutor = MoreExecutors.newDirectExecutorService();
        ExecutorService observation = Executors.newSingleThreadExecutor();
        ParRuntime runtime = ParRuntime.builder()
                .register(callerId, caller)
                .register(failedId, failedExecutor)
                .register(successfulId, successfulExecutor)
                .register(combineId, combineExecutor)
                .register(producerId, producerExecutor)
                .build();

        CountDownLatch membersStarted = new CountDownLatch(2);
        CountDownLatch releaseMembers = new CountDownLatch(1);
        try {
            Par callerPar = runtime.par(callerId);
            Par failedPar = runtime.par(failedId);
            Par successfulPar = runtime.par(successfulId);
            Par combinePar = runtime.par(combineId);
            Par producerPar = runtime.par(producerId);
            TaskKey<String> failedKey = TaskKey.named("failed");
            TaskKey<String> successfulKey = TaskKey.named("successful");
            TaskKey<String> attributedKey = TaskKey.named("attributed");
            TaskKey<String> unattributedKey = TaskKey.named("unattributed");
            TaskKey<String> combineKey = TaskKey.named("combine");
            AtomicBoolean combineRan = new AtomicBoolean();

            Future<TaskBatchResult<TaskGroupResult<String>>> call = observation.submit(() -> callerPar
                    .batch(options("outer"))
                    .map(
                            Collections.singletonList("outer"),
                            ignored -> runtime.group("atomic", TIMEOUT)
                                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                                    .par(failedKey, failedPar, () -> {
                                        membersStarted.countDown();
                                        await(releaseMembers);
                                        throw new IllegalStateException("boom");
                                    })
                                    .par(successfulKey, successfulPar, () -> {
                                        membersStarted.countDown();
                                        await(releaseMembers);
                                        return "ok";
                                    })
                                    .adopt(attributedKey, producerPar, Futures.immediateFuture("ready"))
                                    .adopt(unattributedKey, Futures.immediateFuture("plain"))
                                    .combine(combineKey, combinePar, values -> {
                                        combineRan.set(true);
                                        return "combined";
                                    })
                                    .runAll())
                    .runAll());

            ExecutorDependencyReport during;
            try {
                assertThat(membersStarted.await(5, TimeUnit.SECONDS)).isTrue();
                during = runtime.executorDependencyReport();
                assertGroupDependencies(during, callerId, failedId, successfulId, combineId, producerId);
            } finally {
                releaseMembers.countDown();
            }

            TaskGroupResult<String> group = only(call.get(5, TimeUnit.SECONDS));
            assertThat(group.failedTaskName()).isEqualTo("failed");
            assertThatThrownBy(group::orThrow)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("boom");
            assertThat(group.terminalResult()).isNotNull();
            assertThat(combineRan.get()).isFalse();
            assertGroupDependencies(
                    runtime.executorDependencyReport(), callerId, failedId, successfulId, combineId, producerId);
            assertGroupDependencies(during, callerId, failedId, successfulId, combineId, producerId);
        } finally {
            releaseMembers.countDown();
            close(runtime, caller, failedExecutor, successfulExecutor, combineExecutor, producerExecutor, observation);
        }
    }

    private static BatchOptions options(String name) {
        return BatchOptions.timeout(name, TIMEOUT);
    }

    private static <T> T only(TaskBatchResult<T> result) {
        return result.valuesOrThrow().get(0);
    }

    private static void assertGroupDependencies(
            ExecutorDependencyReport report,
            ParId caller,
            ParId failed,
            ParId successful,
            ParId combine,
            ParId producer) {
        assertThat(report.dependencies())
                .extracting(ExecutorDependencyReport.Dependency::from, ExecutorDependencyReport.Dependency::to)
                .containsExactlyInAnyOrder(
                        tuple(ImmutableSet.of(caller), ImmutableSet.of(failed)),
                        tuple(ImmutableSet.of(caller), ImmutableSet.of(successful)),
                        tuple(ImmutableSet.of(caller), ImmutableSet.of(combine)),
                        tuple(ImmutableSet.of(caller), ImmutableSet.of(producer)));
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("timed out waiting for test coordination");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    private static void close(ParRuntime runtime, ExecutorService... executors) {
        runtime.close();
        try {
            runtime.awaitQuiescence(TIMEOUT);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
        for (ExecutorService executor : executors) {
            executor.shutdownNow();
        }
        for (ExecutorService executor : executors) {
            try {
                executor.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
