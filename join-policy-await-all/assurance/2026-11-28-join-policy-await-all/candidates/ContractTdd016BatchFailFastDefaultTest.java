package io.github.monadrome.parallelinscope.assurance;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Candidate CONTRACT-TDD-016, contract C-8.
 *
 * <p>Precondition: a ParRuntime with one registered default Par; a batch with no joinPolicy call
 * and parallelism(1).
 *
 * <p>Operation sequence: run a three-element batch whose first element fails immediately while the
 * later elements record whether they ran.
 *
 * <p>Observation points: each element's terminal result and the counters of the later elements.
 *
 * <p>Assertions: the default FAIL_FAST policy cancels every unfinished sibling as CANCELLED with
 * ABORTED_BY_FAIL_FAST, the window never submits the later elements so they never run, and
 * termination() is FAILED with the first failure.
 *
 * <p>Uncertainty: none; parallelism(1) makes "not yet submitted" deterministic.
 */
public final class ContractTdd016BatchFailFastDefaultTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void defaultFailFastCancelsUnfinishedSiblings() {
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try (ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("exec-016"), executor)
                .defaultPar(ParId.of("exec-016"))
                .build()) {
            Par par = runtime.defaultPar();
            IllegalStateException boom = new IllegalStateException("CONTRACT-TDD-016");
            AtomicInteger secondRan = new AtomicInteger();
            AtomicInteger thirdRan = new AtomicInteger();

            TaskBatchResult<String> result = par.map(
                    List.of(1, 2, 3),
                    element -> {
                        if (element == 1) {
                            throw boom;
                        }
                        if (element == 2) {
                            secondRan.incrementAndGet();
                            return "two";
                        }
                        thirdRan.incrementAndGet();
                        return "three";
                    },
                    BatchOptions.timeout("CONTRACT-TDD-016", Duration.ofSeconds(30)).parallelism(1));

            assertThat(result.results()).hasSize(3);
            assertThat(result.results().get(0).termination().kind()).isEqualTo(TaskTermination.Kind.FAILED);
            assertThat(result.results().get(0).failureCause().cause()).isSameAs(boom);
            assertThat(result.results().get(1).termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(result.results().get(1).cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
            assertThat(result.results().get(2).termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(result.results().get(2).cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
            assertThat(secondRan.get()).isZero();
            assertThat(thirdRan.get()).isZero();
            assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.FAILED);
            assertThat(result.termination().failure()).isSameAs(boom);
        } finally {
            executor.shutdownNow();
        }
    }
}
