package io.github.monadrome.parallelinscope.assurance;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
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
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Candidate CONTRACT-TDD-005, contract C-3.
 *
 * <p>Precondition: a ParRuntime with one registered default Par; an outer FAIL_FAST batch and an
 * inner AWAIT_ALL batch run on the same Par.
 *
 * <p>Operation sequence: the outer element 0 runs a nested AWAIT_ALL batch whose two elements
 * block; the outer element 1 waits for both inner elements to start and then fails, cancelling the
 * enclosing FAIL_FAST scope.
 *
 * <p>Observation points: the inner batch result captured by outer element 0 and the outer batch
 * result. The nested start latch wait is bounded at 10 seconds.
 *
 * <p>Assertions: the inner batch's unfinished elements end CANCELLED with
 * CANCELLED_BY_PARENT_SCOPE and its termination is CANCELLED with CANCELLED_BY_PARENT_SCOPE; the
 * outer failing element is FAILED and its sibling is CANCELLED with ABORTED_BY_FAIL_FAST.
 *
 * <p>Uncertainty: the outer sibling's exact attribution relies on FAIL_FAST cascade behavior.
 */
public final class ContractTdd005NestedAwaitAllBatchParentCancellationTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void enclosingFailFastCancellationReachesNestedAwaitAllBatch() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(4);
        CountDownLatch innerBlock = new CountDownLatch(1);
        try (ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("exec-005"), executor)
                .defaultPar(ParId.of("exec-005"))
                .build()) {
            Par par = runtime.defaultPar();
            CountDownLatch innerStarted = new CountDownLatch(2);
            AtomicReference<TaskBatchResult<String>> innerRef = new AtomicReference<>();
            IllegalStateException outerBoom = new IllegalStateException("CONTRACT-TDD-005-outer");

            TaskBatchResult<String> outer = par.map(
                    List.of(0, 1),
                    outerElement -> {
                        if (outerElement == 0) {
                            innerRef.set(par.map(
                                    List.of(1, 2),
                                    innerElement -> {
                                        innerStarted.countDown();
                                        Checkpoints.checkAwait(innerBlock);
                                        return "inner-" + innerElement;
                                    },
                                    BatchOptions.timeout("CONTRACT-TDD-005-inner", Duration.ofSeconds(30))
                                            .joinPolicy(JoinPolicy.AWAIT_ALL)));
                            Checkpoints.checkpoint();
                            return "outer-0";
                        }
                        try {
                            if (!innerStarted.await(10, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("inner elements never started");
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(e);
                        }
                        throw outerBoom;
                    },
                    BatchOptions.timeout("CONTRACT-TDD-005-outer", Duration.ofSeconds(30))
                            .joinPolicy(JoinPolicy.FAIL_FAST));

            TaskBatchResult<String> inner = innerRef.get();
            assertThat(inner).isNotNull();
            assertThat(inner.results()).hasSize(2);
            assertThat(inner.results().get(0).termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(inner.results().get(0).cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
            assertThat(inner.results().get(1).termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(inner.results().get(1).cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
            assertThat(inner.termination().kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
            assertThat(inner.termination().cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);

            assertThat(outer.results()).hasSize(2);
            assertThat(outer.results().get(0).termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(outer.results().get(0).cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
            assertThat(outer.results().get(1).termination().kind()).isEqualTo(TaskTermination.Kind.FAILED);
            assertThat(outer.results().get(1).failureCause().cause()).isSameAs(outerBoom);
        } finally {
            innerBlock.countDown();
            executor.shutdownNow();
        }
    }
}
