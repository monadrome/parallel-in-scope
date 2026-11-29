package io.github.monadrome.parallelinscope.assurance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.SettableFuture;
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
 * Candidate CONTRACT-TDD-004, contract C-3.
 *
 * <p>Precondition: a ParRuntime with one registered default Par; an AWAIT_ALL batch.
 *
 * <p>Operation sequence: first expire a short batch deadline after one element failed and one
 * settled; then run a batch whose cancelOn signal is completed while both elements block.
 *
 * <p>Observation points: per-element results, batch termination, and the completion of the
 * cancelOn source. The deadline scenario uses a 300 ms deadline; the cancelOn scenario waits up to
 * 10 seconds for both elements to start.
 *
 * <p>Assertions: expired elements end CANCELLED with DEADLINE_EXCEEDED while settled elements keep
 * their outcomes, and a recorded failure still makes termination() FAILED with that failure;
 * cancelOn cancels unfinished elements as CANCELLED with CANCELLED_BY_CALLER and the scope
 * termination is CANCELLED with CANCELLED_BY_CALLER.
 *
 * <p>Uncertainty: interruption is cooperative; the blocked elements use Checkpoints.checkAwait so
 * they acknowledge cancellation deterministically.
 */
public final class ContractTdd004BatchAwaitAllCancellationSourcesTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void cancellationSourcesStillCancelUnderAwaitAll() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(4);
        CountDownLatch deadlineBlock = new CountDownLatch(1);
        CountDownLatch cancelOnBlock = new CountDownLatch(1);
        try (ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("exec-004"), executor)
                .defaultPar(ParId.of("exec-004"))
                .build()) {
            Par par = runtime.defaultPar();

            IllegalStateException boom = new IllegalStateException("CONTRACT-TDD-004-deadline");
            TaskBatchResult<String> deadlineResult = par.map(
                    List.of(1, 2, 3),
                    element -> {
                        if (element == 1) {
                            throw boom;
                        }
                        if (element == 2) {
                            return "settled";
                        }
                        Checkpoints.checkAwait(deadlineBlock);
                        return "never";
                    },
                    BatchOptions.timeout("CONTRACT-TDD-004-deadline", Duration.ofMillis(300))
                            .joinPolicy(JoinPolicy.AWAIT_ALL));

            assertThat(deadlineResult.results()).hasSize(3);
            assertThat(deadlineResult.results().get(0).termination().kind()).isEqualTo(TaskTermination.Kind.FAILED);
            assertThat(deadlineResult.results().get(1).termination().kind()).isEqualTo(TaskTermination.Kind.SUCCESS);
            assertThat(deadlineResult.results().get(1).termination().value()).isEqualTo("settled");
            assertThat(deadlineResult.results().get(2).termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(deadlineResult.results().get(2).cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.DEADLINE_EXCEEDED);
            assertThat(deadlineResult.termination().kind()).isEqualTo(ScopeTermination.Kind.FAILED);
            assertThat(deadlineResult.termination().failure()).isSameAs(boom);
            assertThatThrownBy(() -> {
                deadlineResult.orThrow();
            }).isSameAs(boom);

            SettableFuture<Object> signal = SettableFuture.create();
            CountDownLatch started = new CountDownLatch(2);
            AtomicReference<TaskBatchResult<String>> cancelResultRef = new AtomicReference<>();
            AtomicReference<Throwable> errorRef = new AtomicReference<>();
            Thread worker = new Thread(
                    () -> {
                        try {
                            cancelResultRef.set(par.map(
                                    List.of(1, 2),
                                    element -> {
                                        started.countDown();
                                        Checkpoints.checkAwait(cancelOnBlock);
                                        return "never";
                                    },
                                    BatchOptions.timeout("CONTRACT-TDD-004-cancel", Duration.ofSeconds(30))
                                            .joinPolicy(JoinPolicy.AWAIT_ALL)
                                            .cancelOn(signal)));
                        } catch (Throwable t) {
                            errorRef.set(t);
                        }
                    },
                    "contract-tdd-004-cancel-worker");
            worker.start();

            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            signal.set(null);
            worker.join(10_000L);
            assertThat(worker.isAlive()).isFalse();
            assertThat(errorRef.get()).isNull();

            TaskBatchResult<String> cancelResult = cancelResultRef.get();
            assertThat(cancelResult).isNotNull();
            assertThat(cancelResult.results()).hasSize(2);
            for (int i = 0; i < 2; i++) {
                assertThat(cancelResult.results().get(i).termination().kind())
                        .isEqualTo(TaskTermination.Kind.CANCELLED);
                assertThat(cancelResult.results().get(i).cancellationReason().kind())
                        .isEqualTo(CancellationReason.Kind.CANCELLED_BY_CALLER);
            }
            assertThat(cancelResult.termination().kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
            assertThat(cancelResult.termination().cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.CANCELLED_BY_CALLER);
        } finally {
            deadlineBlock.countDown();
            cancelOnBlock.countDown();
            executor.shutdownNow();
        }
    }
}
