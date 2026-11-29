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
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Candidate CONTRACT-TDD-003, contract C-2.
 *
 * <p>Precondition: a ParRuntime with one registered default Par, an AWAIT_ALL batch policy, and a
 * timeout long enough not to expire (30 seconds).
 *
 * <p>Operation sequence: run a three-element batch under AWAIT_ALL where element 0 throws and the
 * other two return values; then run the same shape with parallelism(1) so the failing element
 * settles before the sliding window submits its siblings.
 *
 * <p>Observation points: each element's terminal result in results(), the batch termination,
 * failedTaskResult(), orThrow(), valuesOrThrow(), and counters of sibling execution.
 *
 * <p>Assertions: results() has one entry per input in input order; the failing element is FAILED
 * with its throwable and every sibling keeps its own SUCCESS outcome; termination().kind() is
 * FAILED with failure() the first failed element's throwable; failedTaskResult() is that element's
 * result; orThrow() and valuesOrThrow() throw that throwable as-is.
 *
 * <p>Uncertainty: none. The parallelism(1) scenario's latch is counted down by the later elements
 * themselves, so observing a zero count after the map call is a post-condition rather than a
 * timing probe.
 */
public final class ContractTdd003BatchAwaitAllCompletionTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void runsEveryElementToItsOwnOutcomeUnderAwaitAll() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try (ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("exec-003"), executor)
                .defaultPar(ParId.of("exec-003"))
                .build()) {
            Par par = runtime.defaultPar();

            IllegalStateException boomA = new IllegalStateException("CONTRACT-TDD-003-a");
            AtomicInteger secondRan = new AtomicInteger();
            AtomicInteger thirdRan = new AtomicInteger();

            TaskBatchResult<String> resultA = par.map(
                    List.of(1, 2, 3),
                    element -> {
                        if (element == 1) {
                            throw boomA;
                        }
                        if (element == 2) {
                            secondRan.incrementAndGet();
                            return "two";
                        }
                        thirdRan.incrementAndGet();
                        return "three";
                    },
                    BatchOptions.timeout("CONTRACT-TDD-003-a", Duration.ofSeconds(30))
                            .joinPolicy(JoinPolicy.AWAIT_ALL));

            assertThat(resultA.results()).hasSize(3);
            assertThat(resultA.results().get(0).termination().kind()).isEqualTo(TaskTermination.Kind.FAILED);
            assertThat(resultA.results().get(0).failureCause().cause()).isSameAs(boomA);
            assertThat(resultA.results().get(1).termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);
            assertThat(resultA.results().get(1).termination().value()).isEqualTo("two");
            assertThat(resultA.results().get(2).termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);
            assertThat(resultA.results().get(2).termination().value()).isEqualTo("three");
            assertThat(secondRan.get()).isEqualTo(1);
            assertThat(thirdRan.get()).isEqualTo(1);

            assertThat(resultA.termination().kind()).isEqualTo(ScopeTermination.Kind.FAILED);
            assertThat(resultA.termination().failure()).isSameAs(boomA);
            assertThat(resultA.failedTaskResult()).isPresent();
            assertThat(resultA.failedTaskResult().get()).isSameAs(resultA.results().get(0));
            assertThatThrownBy(() -> {
                resultA.orThrow();
            }).isSameAs(boomA);
            assertThatThrownBy(() -> {
                resultA.valuesOrThrow();
            }).isSameAs(boomA);

            CountDownLatch laterRan = new CountDownLatch(2);
            IllegalStateException boomB = new IllegalStateException("CONTRACT-TDD-003-b");
            TaskBatchResult<String> resultB = par.map(
                    List.of(1, 2, 3),
                    element -> {
                        if (element == 1) {
                            throw boomB;
                        }
                        laterRan.countDown();
                        return "v" + element;
                    },
                    BatchOptions.timeout("CONTRACT-TDD-003-b", Duration.ofSeconds(30))
                            .joinPolicy(JoinPolicy.AWAIT_ALL)
                            .parallelism(1));

            assertThat(laterRan.getCount()).isZero();
            assertThat(resultB.results()).hasSize(3);
            assertThat(resultB.results().get(0).termination().kind()).isEqualTo(TaskTermination.Kind.FAILED);
            assertThat(resultB.results().get(0).failureCause().cause()).isSameAs(boomB);
            assertThat(resultB.results().get(1).termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);
            assertThat(resultB.results().get(1).termination().value()).isEqualTo("v2");
            assertThat(resultB.results().get(2).termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);
            assertThat(resultB.results().get(2).termination().value()).isEqualTo("v3");
            assertThat(resultB.termination().kind()).isEqualTo(ScopeTermination.Kind.FAILED);
            assertThat(resultB.termination().failure()).isSameAs(boomB);
        } finally {
            executor.shutdownNow();
        }
    }
}
