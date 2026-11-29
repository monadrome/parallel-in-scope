package io.github.monadrome.parallelinscope.assurance;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.JoinPolicy;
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
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Candidate CONTRACT-TDD-018, contract C-9.
 *
 * <p>Precondition: a ParRuntime with one registered default Par used for both outer and nested
 * batches.
 *
 * <p>Operation sequence: run an AWAIT_ALL outer batch whose element 0 runs a nested batch without a
 * joinPolicy call; then run a FAIL_FAST outer batch whose element 0 runs a nested AWAIT_ALL batch.
 *
 * <p>Observation points: the nested batch's element results and the outer batch's termination.
 *
 * <p>Assertions: a nested scope without its own joinPolicy defaults to FAIL_FAST (its sibling ends
 * CANCELLED with ABORTED_BY_FAIL_FAST and never runs) while the AWAIT_ALL outer scope still
 * succeeds; an AWAIT_ALL scope nested in a FAIL_FAST scope keeps AWAIT_ALL among its own members
 * while the enclosing scope is not cancelled.
 *
 * <p>Uncertainty: none; parallelism(1) makes the unsubmitted sibling deterministic in the first
 * nested scenario.
 */
public final class ContractTdd018PerScopePolicyTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void policyIsDeclaredPerScopeAndNeverInherited() {
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try (ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("exec-018"), executor)
                .defaultPar(ParId.of("exec-018"))
                .build()) {
            Par par = runtime.defaultPar();

            AtomicInteger nestedSecondRan = new AtomicInteger();
            AtomicReference<TaskBatchResult<String>> nestedRef = new AtomicReference<>();
            TaskBatchResult<String> outerAwaitAll = par.map(
                    List.of(0, 1),
                    outerElement -> {
                        if (outerElement == 0) {
                            nestedRef.set(par.map(
                                    List.of("a", "b"),
                                    innerElement -> {
                                        if (innerElement.equals("a")) {
                                            throw new IllegalStateException("CONTRACT-TDD-018-inner");
                                        }
                                        nestedSecondRan.incrementAndGet();
                                        return "b-value";
                                    },
                                    BatchOptions.timeout("CONTRACT-TDD-018-inner", Duration.ofSeconds(30))
                                            .parallelism(1)));
                            return "outer-0";
                        }
                        return "outer-1";
                    },
                    BatchOptions.timeout("CONTRACT-TDD-018-outer", Duration.ofSeconds(30))
                            .joinPolicy(JoinPolicy.AWAIT_ALL));

            TaskBatchResult<String> nested = nestedRef.get();
            assertThat(nested).isNotNull();
            assertThat(nested.results()).hasSize(2);
            assertThat(nested.results().get(0).termination().kind()).isEqualTo(TaskTermination.Kind.FAILED);
            assertThat(nested.results().get(1).termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(nested.results().get(1).cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
            assertThat(nestedSecondRan.get()).isZero();
            assertThat(nested.termination().kind()).isEqualTo(ScopeTermination.Kind.FAILED);
            assertThat(outerAwaitAll.termination().kind()).isEqualTo(ScopeTermination.Kind.SUCCESS);
            assertThat(outerAwaitAll.results().get(0).termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);
            assertThat(outerAwaitAll.results().get(1).termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);

            AtomicReference<TaskBatchResult<String>> nestedAwaitAllRef = new AtomicReference<>();
            TaskBatchResult<String> outerFailFast = par.map(
                    List.of(0, 1),
                    outerElement -> {
                        if (outerElement == 0) {
                            nestedAwaitAllRef.set(par.map(
                                    List.of("a", "b"),
                                    innerElement -> {
                                        if (innerElement.equals("a")) {
                                            throw new IllegalStateException("CONTRACT-TDD-018-inner-await");
                                        }
                                        return "b-value";
                                    },
                                    BatchOptions.timeout("CONTRACT-TDD-018-inner-await", Duration.ofSeconds(30))
                                            .joinPolicy(JoinPolicy.AWAIT_ALL)));
                            return "outer-0";
                        }
                        return "outer-1";
                    },
                    BatchOptions.timeout("CONTRACT-TDD-018-outer-failfast", Duration.ofSeconds(30)));

            TaskBatchResult<String> nestedAwaitAll = nestedAwaitAllRef.get();
            assertThat(nestedAwaitAll).isNotNull();
            assertThat(nestedAwaitAll.results()).hasSize(2);
            assertThat(nestedAwaitAll.results().get(0).termination().kind()).isEqualTo(TaskTermination.Kind.FAILED);
            assertThat(nestedAwaitAll.results().get(1).termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);
            assertThat(nestedAwaitAll.results().get(1).termination().value()).isEqualTo("b-value");
            assertThat(nestedAwaitAll.termination().kind()).isEqualTo(ScopeTermination.Kind.FAILED);
            assertThat(outerFailFast.termination().kind()).isEqualTo(ScopeTermination.Kind.SUCCESS);
            assertThat(outerFailFast.results().get(0).termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);
            assertThat(outerFailFast.results().get(1).termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);
        } finally {
            executor.shutdownNow();
        }
    }
}
