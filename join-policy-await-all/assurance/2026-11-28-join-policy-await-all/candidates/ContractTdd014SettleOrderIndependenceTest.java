package io.github.monadrome.parallelinscope.assurance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Candidate CONTRACT-TDD-014, contract C-7.
 *
 * <p>Precondition: a ParRuntime with one registered default Par; AWAIT_ALL batch and group with 30
 * second deadlines.
 *
 * <p>Operation sequence: for a batch, element 1 fails and releases element 0, which then fails;
 * for a group, the second declared member fails and releases the first, which then fails.
 *
 * <p>Observation points: termination(), failedTaskResult()/failedTaskName(), and orThrow(). The
 * latch awaits inside user code are bounded at 10 seconds.
 *
 * <p>Assertions: the selected failure is the element/member earlier in input/declaration order even
 * though it settled after the later one; failedTaskResult() and orThrow() select that same failure.
 *
 * <p>Uncertainty: none; latches, not timers, control the settle order.
 */
public final class ContractTdd014SettleOrderIndependenceTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void selectedFailureIsIndependentOfSettleOrder() {
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try (ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("exec-014"), executor)
                .defaultPar(ParId.of("exec-014"))
                .build()) {
            Par par = runtime.defaultPar();

            CountDownLatch batchLaterSettled = new CountDownLatch(1);
            IllegalStateException batchFirstBoom = new IllegalStateException("CONTRACT-TDD-014-batch-first");
            IllegalStateException batchSecondBoom = new IllegalStateException("CONTRACT-TDD-014-batch-second");
            TaskBatchResult<String> batch = par.map(
                    List.of(0, 1),
                    element -> {
                        if (element == 0) {
                            try {
                                batchLaterSettled.await(10, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            throw batchFirstBoom;
                        }
                        try {
                            throw batchSecondBoom;
                        } finally {
                            batchLaterSettled.countDown();
                        }
                    },
                    BatchOptions.timeout("CONTRACT-TDD-014-batch", Duration.ofSeconds(30))
                            .joinPolicy(JoinPolicy.AWAIT_ALL));

            assertThat(batch.results()).hasSize(2);
            assertThat(batch.results().get(0).termination().kind()).isEqualTo(TaskTermination.Kind.FAILED);
            assertThat(batch.results().get(0).failureCause().cause()).isSameAs(batchFirstBoom);
            assertThat(batch.results().get(1).termination().kind()).isEqualTo(TaskTermination.Kind.FAILED);
            assertThat(batch.results().get(1).failureCause().cause()).isSameAs(batchSecondBoom);
            assertThat(batch.termination().kind()).isEqualTo(ScopeTermination.Kind.FAILED);
            assertThat(batch.termination().failure()).isSameAs(batchFirstBoom);
            assertThat(batch.failedTaskResult()).isPresent();
            assertThat(batch.failedTaskResult().get()).isSameAs(batch.results().get(0));
            assertThatThrownBy(() -> {
                batch.orThrow();
            }).isSameAs(batchFirstBoom);

            CountDownLatch groupLaterSettled = new CountDownLatch(1);
            IllegalStateException groupFirstBoom = new IllegalStateException("CONTRACT-TDD-014-group-first");
            IllegalStateException groupSecondBoom = new IllegalStateException("CONTRACT-TDD-014-group-second");
            TaskGroupResult<Void> group = runtime.group("CONTRACT-TDD-014-group", Duration.ofSeconds(30))
                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                    .par(TaskKey.named("first-014"), par, () -> {
                        try {
                            groupLaterSettled.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        throw groupFirstBoom;
                    })
                    .par(TaskKey.named("second-014"), par, () -> {
                        try {
                            throw groupSecondBoom;
                        } finally {
                            groupLaterSettled.countDown();
                        }
                    })
                    .runAll();

            assertThat(group.resultOf("first-014").termination().kind()).isEqualTo(TaskTermination.Kind.FAILED);
            assertThat(group.resultOf("second-014").termination().kind()).isEqualTo(TaskTermination.Kind.FAILED);
            assertThat(group.termination().kind()).isEqualTo(ScopeTermination.Kind.FAILED);
            assertThat(group.termination().failedTask()).isEqualTo("first-014");
            assertThat(group.failedTaskName()).isEqualTo("first-014");
            assertThat(group.failedTaskResult()).isPresent();
            assertThat(group.failedTaskResult().get()).isSameAs(group.resultOf("first-014"));
            assertThatThrownBy(() -> {
                group.orThrow();
            }).isSameAs(groupFirstBoom);
        } finally {
            executor.shutdownNow();
        }
    }
}
