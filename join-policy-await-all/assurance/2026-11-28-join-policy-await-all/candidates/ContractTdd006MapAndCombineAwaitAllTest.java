package io.github.monadrome.parallelinscope.assurance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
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
 * Candidate CONTRACT-TDD-006, contract C-4.
 *
 * <p>Precondition: a ParRuntime with one registered default Par used for both elements and the
 * terminal combine; AWAIT_ALL batches with a 30 second deadline.
 *
 * <p>Operation sequence: run mapAndCombine where every element succeeds; then run mapAndCombine
 * where element 0 fails and the others succeed.
 *
 * <p>Observation points: the combiner invocation counter, terminalValueOrThrow(), terminalResult(),
 * termination(), and elapsed time of the failing run. The failing run asserts a return before its
 * 30 second deadline using a 10 second absence window.
 *
 * <p>Assertions: on success the combiner runs exactly once with values in input order and the
 * terminal value is returned with SUCCESS termination; on failure every element runs to its own
 * outcome, the combiner never runs, terminalResult() is CANCELLED with ABORTED_BY_FAIL_FAST,
 * termination() is FAILED with the first element failure, and orThrow()/terminalValueOrThrow()
 * throw that element failure as-is.
 *
 * <p>Uncertainty: none.
 */
public final class ContractTdd006MapAndCombineAwaitAllTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void terminalCombineRunsOnlyWhenEveryElementSucceeded() {
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try (ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("exec-006"), executor)
                .defaultPar(ParId.of("exec-006"))
                .build()) {
            Par par = runtime.defaultPar();

            AtomicInteger combineRuns = new AtomicInteger();
            BatchCombinedResult<Integer, Integer> success = par.mapAndCombine(
                    List.of(1, 2, 3),
                    element -> element,
                    BatchOptions.timeout("CONTRACT-TDD-006-ok", Duration.ofSeconds(30))
                            .joinPolicy(JoinPolicy.AWAIT_ALL),
                    par,
                    values -> {
                        combineRuns.incrementAndGet();
                        int sum = 0;
                        for (Integer value : values) {
                            sum += value;
                        }
                        return sum;
                    });

            assertThat(combineRuns.get()).isEqualTo(1);
            assertThat(success.terminalValueOrThrow()).isEqualTo(6);
            assertThat(success.terminalResult().successful()).isTrue();
            assertThat(success.termination().kind()).isEqualTo(ScopeTermination.Kind.SUCCESS);
            assertThat(success.batchResult().results()).hasSize(3);

            IllegalStateException boom = new IllegalStateException("CONTRACT-TDD-006-bad");
            AtomicInteger skippedCombineRuns = new AtomicInteger();
            long start = System.nanoTime();
            BatchCombinedResult<Integer, Integer> failure = par.mapAndCombine(
                    List.of(1, 2, 3),
                    element -> {
                        if (element == 1) {
                            throw boom;
                        }
                        return element;
                    },
                    BatchOptions.timeout("CONTRACT-TDD-006-bad", Duration.ofSeconds(30))
                            .joinPolicy(JoinPolicy.AWAIT_ALL),
                    par,
                    values -> {
                        skippedCombineRuns.incrementAndGet();
                        throw new AssertionError("combiner must not run");
                    });
            long elapsedMillis = (System.nanoTime() - start) / 1_000_000L;

            assertThat(elapsedMillis).isLessThan(10_000L);
            assertThat(skippedCombineRuns.get()).isZero();
            assertThat(failure.batchResult().results()).hasSize(3);
            assertThat(failure.batchResult().results().get(0).termination().kind())
                    .isEqualTo(TaskTermination.Kind.FAILED);
            assertThat(failure.batchResult().results().get(0).failureCause().cause()).isSameAs(boom);
            assertThat(failure.batchResult().results().get(1).termination().kind())
                    .isEqualTo(TaskTermination.Kind.SUCCESS);
            assertThat(failure.batchResult().results().get(2).termination().kind())
                    .isEqualTo(TaskTermination.Kind.SUCCESS);
            assertThat(failure.terminalResult().termination().kind())
                    .isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(failure.terminalResult().cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
            assertThat(failure.termination().kind()).isEqualTo(ScopeTermination.Kind.FAILED);
            assertThat(failure.termination().failure()).isSameAs(boom);
            assertThatThrownBy(() -> {
                failure.orThrow();
            }).isSameAs(boom);
            assertThatThrownBy(() -> {
                failure.terminalValueOrThrow();
            }).isSameAs(boom);
        } finally {
            executor.shutdownNow();
        }
    }
}
