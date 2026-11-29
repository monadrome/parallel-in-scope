package io.github.monadrome.parallelinscope.assurance;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.JoinPolicy;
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
 * Candidate CONTRACT-TDD-015, contract C-7.
 *
 * <p>Precondition: a ParRuntime with one registered default Par and an AWAIT_ALL group whose draft
 * is created and run on a separate worker thread.
 *
 * <p>Operation sequence: the worker thread declares an adopted source, a member that blocks and
 * then fails, and a succeeding member; the test thread cancels the adopted source before the
 * blocking member is released to fail.
 *
 * <p>Observation points: each member's terminal result and the group termination. The start wait is
 * bounded at 10 seconds.
 *
 * <p>Assertions: the adopted member ends CANCELLED with CANCELLED_BY_CALLER, the blocking member
 * ends FAILED after the cancellation, and termination() is FAILED naming the failed member, so a
 * recorded failure outranks the earlier cancellation.
 *
 * <p>Uncertainty: the contract's deadline and cancelOn cancellation variants also cancel the
 * failing member before it can fail, so only the direct-member-cancellation variant is exercised
 * here.
 */
public final class ContractTdd015FailureOutranksCancellationTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void recordedFailureOutranksAnEarlierCancellation() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(4);
        SettableFuture<String> adoptedSource = SettableFuture.create();
        CountDownLatch releaseFailingMember = new CountDownLatch(1);
        try (ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("exec-015"), executor)
                .defaultPar(ParId.of("exec-015"))
                .build()) {
            Par par = runtime.defaultPar();
            CountDownLatch memberStarted = new CountDownLatch(1);
            IllegalStateException boom = new IllegalStateException("CONTRACT-TDD-015");
            AtomicReference<TaskGroupResult<Void>> resultRef = new AtomicReference<>();
            AtomicReference<Throwable> errorRef = new AtomicReference<>();

            Thread worker = new Thread(
                    () -> {
                        try {
                            TaskGroupResult<Void> result = runtime.group("CONTRACT-TDD-015", Duration.ofSeconds(30))
                                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                                    .adopt(TaskKey.named("adopted-015"), adoptedSource)
                                    .par(TaskKey.named("waiter-015"), par, () -> {
                                        memberStarted.countDown();
                                        try {
                                            releaseFailingMember.await(10, TimeUnit.SECONDS);
                                        } catch (InterruptedException e) {
                                            Thread.currentThread().interrupt();
                                        }
                                        throw boom;
                                    })
                                    .par(TaskKey.named("done-015"), par, () -> "done")
                                    .runAll();
                            resultRef.set(result);
                        } catch (Throwable t) {
                            errorRef.set(t);
                        }
                    },
                    "contract-tdd-015-worker");
            worker.start();

            assertThat(memberStarted.await(10, TimeUnit.SECONDS)).isTrue();
            adoptedSource.cancel(true);
            releaseFailingMember.countDown();
            worker.join(10_000L);
            assertThat(worker.isAlive()).isFalse();
            assertThat(errorRef.get()).isNull();

            TaskGroupResult<Void> result = resultRef.get();
            assertThat(result).isNotNull();
            assertThat(result.resultOf("adopted-015").termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(result.resultOf("adopted-015").cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.CANCELLED_BY_CALLER);
            assertThat(result.resultOf("waiter-015").termination().kind()).isEqualTo(TaskTermination.Kind.FAILED);
            assertThat(result.resultOf("waiter-015").failureCause().cause()).isSameAs(boom);
            assertThat(result.resultOf("done-015").termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);
            assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.FAILED);
            assertThat(result.termination().failedTask()).isEqualTo("waiter-015");
            assertThat(result.termination().failure()).isSameAs(boom);
        } finally {
            releaseFailingMember.countDown();
            executor.shutdownNow();
        }
    }
}
