package io.github.monadrome.parallelinscope.assurance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Candidate CONTRACT-TDD-009, contract C-5.
 *
 * <p>Precondition: a ParRuntime with one registered default Par; AWAIT_ALL groups with a 30 second
 * deadline.
 *
 * <p>Operation sequence: run a group whose two members succeed and whose combine sums them; then
 * run a group whose first member fails, whose second member succeeds, and whose combine must be
 * skipped.
 *
 * <p>Observation points: the combiner invocation counters, terminalValueOrThrow(), terminalResult(),
 * termination(), and the elapsed time of the failing run. The failing run asserts a return before
 * its 30 second deadline using a 10 second absence window.
 *
 * <p>Assertions: on success the combine runs once and terminalValueOrThrow() returns its value with
 * SUCCESS termination; on failure every member keeps its own outcome, the combine never runs,
 * terminalResult() is CANCELLED with ABORTED_BY_FAIL_FAST, termination() is FAILED with the member
 * failure, and terminalValueOrThrow() throws that failure as-is.
 *
 * <p>Uncertainty: none.
 */
public final class ContractTdd009GroupAwaitAllCombineTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void terminalCombineRunsOnlyWhenEveryMemberSucceeded() {
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try (ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("exec-009"), executor)
                .defaultPar(ParId.of("exec-009"))
                .build()) {
            Par par = runtime.defaultPar();

            TaskKey<Integer> a = TaskKey.named("a-009");
            TaskKey<Integer> b = TaskKey.named("b-009");
            AtomicInteger combineRuns = new AtomicInteger();
            TaskGroupResult<Integer> success = runtime.group("CONTRACT-TDD-009-ok", Duration.ofSeconds(30))
                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                    .par(a, par, () -> 1)
                    .par(b, par, () -> 2)
                    .combine(TaskKey.named("sum-009"), par, values -> {
                        combineRuns.incrementAndGet();
                        return values.valueOf(a).intValue() + values.valueOf(b).intValue();
                    })
                    .runAll();

            assertThat(combineRuns.get()).isEqualTo(1);
            assertThat(success.terminalValueOrThrow()).isEqualTo(3);
            assertThat(success.terminalResult().successful()).isTrue();
            assertThat(success.termination().kind()).isEqualTo(ScopeTermination.Kind.SUCCESS);

            TaskKey<Integer> c = TaskKey.named("c-009");
            TaskKey<Integer> d = TaskKey.named("d-009");
            IllegalStateException boom = new IllegalStateException("CONTRACT-TDD-009-bad");
            AtomicInteger skippedCombineRuns = new AtomicInteger();
            long start = System.nanoTime();
            TaskGroupResult<Integer> failure = runtime.group("CONTRACT-TDD-009-bad", Duration.ofSeconds(30))
                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                    .par(c, par, () -> {
                        throw boom;
                    })
                    .par(d, par, () -> 2)
                    .combine(TaskKey.named("sum-bad-009"), par, values -> {
                        skippedCombineRuns.incrementAndGet();
                        throw new AssertionError("combiner must not run");
                    })
                    .runAll();
            long elapsedMillis = (System.nanoTime() - start) / 1_000_000L;

            assertThat(elapsedMillis).isLessThan(10_000L);
            assertThat(skippedCombineRuns.get()).isZero();
            assertThat(failure.resultOf(c).termination().kind()).isEqualTo(TaskTermination.Kind.FAILED);
            assertThat(failure.resultOf(c).failureCause().cause()).isSameAs(boom);
            assertThat(failure.resultOf(d).termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);
            assertThat(failure.resultOf(d).termination().value()).isEqualTo(2);
            assertThat(failure.terminalResult().termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(failure.terminalResult().cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
            assertThat(failure.termination().kind()).isEqualTo(ScopeTermination.Kind.FAILED);
            assertThat(failure.termination().failure()).isSameAs(boom);
            assertThatThrownBy(() -> {
                failure.terminalValueOrThrow();
            }).isSameAs(boom);
        } finally {
            executor.shutdownNow();
        }
    }
}
