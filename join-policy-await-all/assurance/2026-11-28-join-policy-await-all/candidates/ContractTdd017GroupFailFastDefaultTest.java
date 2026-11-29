package io.github.monadrome.parallelinscope.assurance;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Candidate CONTRACT-TDD-017, contract C-8 (and the group-default rule of C-1).
 *
 * <p>Precondition: a ParRuntime with one registered default Par and groups declared without a
 * joinPolicy call, so they default to FAIL_FAST.
 *
 * <p>Operation sequence: run a group whose first member fails and whose sibling blocks; then run a
 * group whose adopted source is cancelled directly while a blocking sibling runs.
 *
 * <p>Observation points: each member's terminal result and the group termination. The start wait in
 * the direct-cancellation scenario is bounded at 10 seconds.
 *
 * <p>Assertions: a member failure cancels siblings as CANCELLED with ABORTED_BY_FAIL_FAST; a direct
 * member cancellation cancels siblings as CANCELLED with CANCELLED_BY_PARENT_SCOPE, and with no
 * failure termination() is CANCELLED with CANCELLED_BY_MEMBER naming that member.
 *
 * <p>Uncertainty: none; blocking members acknowledge cancellation through Checkpoints.checkAwait.
 */
public final class ContractTdd017GroupFailFastDefaultTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void defaultFailFastCancelsSiblingsOnFailureAndDirectCancellation() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(4);
        CountDownLatch failureBlock = new CountDownLatch(1);
        CountDownLatch directBlock = new CountDownLatch(1);
        try (ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("exec-017"), executor)
                .defaultPar(ParId.of("exec-017"))
                .build()) {
            Par par = runtime.defaultPar();

            IllegalStateException boom = new IllegalStateException("CONTRACT-TDD-017-fail");
            TaskGroupResult<Void> failure = runtime.group("CONTRACT-TDD-017-fail", Duration.ofSeconds(30))
                    .par(TaskKey.named("fail-017"), par, () -> {
                        throw boom;
                    })
                    .par(TaskKey.named("blocked-017"), par, () -> {
                        Checkpoints.checkAwait(failureBlock);
                        return "x";
                    })
                    .runAll();

            assertThat(failure.resultOf("fail-017").termination().kind()).isEqualTo(TaskTermination.Kind.FAILED);
            assertThat(failure.resultOf("blocked-017").termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(failure.resultOf("blocked-017").cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
            assertThat(failure.termination().kind()).isEqualTo(ScopeTermination.Kind.FAILED);
            assertThat(failure.termination().failure()).isSameAs(boom);

            SettableFuture<String> adoptedSource = SettableFuture.create();
            CountDownLatch directMemberStarted = new CountDownLatch(1);
            AtomicReference<TaskGroupResult<Void>> directRef = new AtomicReference<>();
            AtomicReference<Throwable> errorRef = new AtomicReference<>();
            Thread worker = new Thread(
                    () -> {
                        try {
                            TaskGroupResult<Void> result = runtime.group("CONTRACT-TDD-017-direct", Duration.ofSeconds(30))
                                    .adopt(TaskKey.named("adopted-017"), adoptedSource)
                                    .par(TaskKey.named("worker-017"), par, () -> {
                                        directMemberStarted.countDown();
                                        Checkpoints.checkAwait(directBlock);
                                        return "x";
                                    })
                                    .runAll();
                            directRef.set(result);
                        } catch (Throwable t) {
                            errorRef.set(t);
                        }
                    },
                    "contract-tdd-017-direct-worker");
            worker.start();

            assertThat(directMemberStarted.await(10, TimeUnit.SECONDS)).isTrue();
            adoptedSource.cancel(true);
            worker.join(10_000L);
            assertThat(worker.isAlive()).isFalse();
            assertThat(errorRef.get()).isNull();

            TaskGroupResult<Void> direct = directRef.get();
            assertThat(direct).isNotNull();
            assertThat(direct.resultOf("adopted-017").termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(direct.resultOf("adopted-017").cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.CANCELLED_BY_CALLER);
            assertThat(direct.resultOf("worker-017").termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(direct.resultOf("worker-017").cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
            assertThat(direct.termination().kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
            assertThat(direct.termination().cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.CANCELLED_BY_MEMBER);
            assertThat(direct.termination().cancellationReason().source()).isEqualTo("adopted-017");
        } finally {
            failureBlock.countDown();
            directBlock.countDown();
            executor.shutdownNow();
        }
    }
}
