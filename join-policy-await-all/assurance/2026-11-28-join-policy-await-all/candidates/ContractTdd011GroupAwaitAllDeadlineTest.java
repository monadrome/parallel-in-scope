package io.github.monadrome.parallelinscope.assurance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Candidate CONTRACT-TDD-011, contract C-6.
 *
 * <p>Precondition: a ParRuntime with one registered default Par and an AWAIT_ALL group with a 300
 * millisecond deadline.
 *
 * <p>Operation sequence: declare a failing member, a member that settles successfully, a blocking
 * member, and an adopted source that never settles, then runAll until the deadline expires.
 *
 * <p>Observation points: each member's terminal result, the adopted source's cancelled state, and
 * the group termination.
 *
 * <p>Assertions: the blocking member and the adopted source end CANCELLED with DEADLINE_EXCEEDED,
 * the adopted source is cancelled, the settled members keep their outcomes, and the recorded
 * failure still makes termination() FAILED with that member.
 *
 * <p>Uncertainty: none; the blocking member acknowledges cancellation through
 * Checkpoints.checkAwait.
 */
public final class ContractTdd011GroupAwaitAllDeadlineTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void deadlineCancelsUnfinishedMembersAndAdoptedSources() {
        ExecutorService executor = Executors.newFixedThreadPool(4);
        SettableFuture<String> adoptedSource = SettableFuture.create();
        CountDownLatch block = new CountDownLatch(1);
        try (ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("exec-011"), executor)
                .defaultPar(ParId.of("exec-011"))
                .build()) {
            Par par = runtime.defaultPar();
            IllegalStateException boom = new IllegalStateException("CONTRACT-TDD-011");

            TaskGroupResult<Void> result = runtime.group("CONTRACT-TDD-011", Duration.ofMillis(300))
                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                    .par(TaskKey.named("fail-011"), par, () -> {
                        throw boom;
                    })
                    .par(TaskKey.named("done-011"), par, () -> "settled")
                    .par(TaskKey.named("blocked-011"), par, () -> {
                        Checkpoints.checkAwait(block);
                        return "never";
                    })
                    .adopt(TaskKey.named("adopted-011"), adoptedSource)
                    .runAll();

            assertThat(result.resultOf("fail-011").termination().kind()).isEqualTo(TaskTermination.Kind.FAILED);
            assertThat(result.resultOf("done-011").termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);
            assertThat(result.resultOf("done-011").termination().value()).isEqualTo("settled");
            assertThat(result.resultOf("blocked-011").termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(result.resultOf("blocked-011").cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.DEADLINE_EXCEEDED);
            assertThat(result.resultOf("adopted-011").termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(result.resultOf("adopted-011").cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.DEADLINE_EXCEEDED);
            assertThat(adoptedSource.isCancelled()).isTrue();

            assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.FAILED);
            assertThat(result.termination().failure()).isSameAs(boom);
            assertThat(result.failedTaskName()).isEqualTo("fail-011");
            assertThatThrownBy(() -> {
                result.orThrow();
            }).isSameAs(boom);
        } finally {
            block.countDown();
            executor.shutdownNow();
        }
    }
}
