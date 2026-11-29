package io.github.monadrome.parallelinscope.assurance;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskOptions;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Candidate CONTRACT-TDD-013, contract C-6.
 *
 * <p>Precondition: a ParRuntime with one registered default Par and an AWAIT_ALL group with a 30
 * second group deadline.
 *
 * <p>Operation sequence: declare a member with a 200 millisecond TaskOptions timeout and a sibling
 * that inherits the group deadline, both blocking, then runAll.
 *
 * <p>Observation points: each member's terminal result, the group termination, and the elapsed time
 * of runAll. The elapsed-time assertion uses a 10 second absence window against the 30 second group
 * deadline.
 *
 * <p>Assertions: the member's own deadline cancels the whole group; both members end CANCELLED with
 * DEADLINE_EXCEEDED and termination() is CANCELLED with DEADLINE_EXCEEDED.
 *
 * <p>Uncertainty: none; both members acknowledge cancellation through Checkpoints.checkAwait.
 */
public final class ContractTdd013GroupMemberDeadlineCancelsGroupTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void shorterMemberDeadlineCancelsTheWholeGroup() {
        ExecutorService executor = Executors.newFixedThreadPool(4);
        CountDownLatch block = new CountDownLatch(1);
        try (ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("exec-013"), executor)
                .defaultPar(ParId.of("exec-013"))
                .build()) {
            Par par = runtime.defaultPar();
            long start = System.nanoTime();
            TaskGroupResult<Void> result = runtime.group("CONTRACT-TDD-013", Duration.ofSeconds(30))
                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                    .par(TaskKey.named("short-013"), par, TaskOptions.timeout(Duration.ofMillis(200)), () -> {
                        Checkpoints.checkAwait(block);
                        return "x";
                    })
                    .par(TaskKey.named("other-013"), par, () -> {
                        Checkpoints.checkAwait(block);
                        return "y";
                    })
                    .runAll();
            long elapsedMillis = (System.nanoTime() - start) / 1_000_000L;

            assertThat(elapsedMillis).isLessThan(10_000L);
            assertThat(result.resultOf("short-013").termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(result.resultOf("short-013").cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.DEADLINE_EXCEEDED);
            assertThat(result.resultOf("other-013").termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(result.resultOf("other-013").cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.DEADLINE_EXCEEDED);
            assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
            assertThat(result.termination().cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.DEADLINE_EXCEEDED);
        } finally {
            block.countDown();
            executor.shutdownNow();
        }
    }
}
