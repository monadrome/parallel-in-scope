package io.github.monadrome.parallelinscope.assurance;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.ImmediateResult;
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
 * Candidate CONTRACT-TDD-010, contract C-5.
 *
 * <p>Precondition: a ParRuntime with one registered default Par and an AWAIT_ALL group whose
 * draft is created and run on a separate worker thread.
 *
 * <p>Operation sequence: the worker thread declares an adopted source and a blocking par member,
 * signals that the member started, then calls runAll; the test thread cancels the adopted source
 * while runAll runs, then releases the blocking member.
 *
 * <p>Observation points: each member's terminal result and the group termination. The start wait is
 * bounded at 10 seconds.
 *
 * <p>Assertions: the adopted member ends CANCELLED with CANCELLED_BY_CALLER; the other member keeps
 * its SUCCESS result; termination() is CANCELLED with CANCELLED_BY_MEMBER whose source() is the
 * adopted member's name.
 *
 * <p>Uncertainty: none; the member start latch guarantees the source was admitted before
 * cancellation.
 */
public final class ContractTdd010GroupAwaitAllDirectMemberCancellationTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void directMemberCancellationEndsOnlyThatMember() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(4);
        SettableFuture<String> adoptedSource = SettableFuture.create();
        CountDownLatch memberStarted = new CountDownLatch(1);
        CountDownLatch releaseMember = new CountDownLatch(1);
        try (ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("exec-010"), executor)
                .defaultPar(ParId.of("exec-010"))
                .build()) {
            Par par = runtime.defaultPar();
            AtomicReference<TaskGroupResult<Void>> resultRef = new AtomicReference<>();
            AtomicReference<Throwable> errorRef = new AtomicReference<>();

            Thread worker = new Thread(
                    () -> {
                        try {
                            TaskGroupResult<Void> result = runtime.group("CONTRACT-TDD-010", Duration.ofSeconds(30))
                                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                                    .adopt(TaskKey.named("adopted-010"), adoptedSource)
                                    .par(TaskKey.named("worker-010"), par, () -> {
                                        memberStarted.countDown();
                                        Checkpoints.checkAwait(releaseMember);
                                        return "worker-done";
                                    })
                                    .runAll();
                            resultRef.set(result);
                        } catch (Throwable t) {
                            errorRef.set(t);
                        }
                    },
                    "contract-tdd-010-worker");
            worker.start();

            assertThat(memberStarted.await(10, TimeUnit.SECONDS)).isTrue();
            adoptedSource.cancel(true);
            releaseMember.countDown();
            worker.join(10_000L);
            assertThat(worker.isAlive()).isFalse();
            assertThat(errorRef.get()).isNull();

            TaskGroupResult<Void> result = resultRef.get();
            assertThat(result).isNotNull();
            ImmediateResult<?> adopted = result.results().get("adopted-010");
            assertThat(adopted.termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(adopted.cancellationReason().kind()).isEqualTo(CancellationReason.Kind.CANCELLED_BY_CALLER);
            ImmediateResult<?> workerResult = result.results().get("worker-010");
            assertThat(workerResult.termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);
            assertThat(workerResult.termination().value()).isEqualTo("worker-done");
            assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
            assertThat(result.termination().cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.CANCELLED_BY_MEMBER);
            assertThat(result.termination().cancellationReason().source()).isEqualTo("adopted-010");
        } finally {
            releaseMember.countDown();
            executor.shutdownNow();
        }
    }
}
