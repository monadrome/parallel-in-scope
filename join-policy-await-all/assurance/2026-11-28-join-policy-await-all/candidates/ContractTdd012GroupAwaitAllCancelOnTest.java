package io.github.monadrome.parallelinscope.assurance;

import static org.assertj.core.api.Assertions.assertThat;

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
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Candidate CONTRACT-TDD-012, contract C-6.
 *
 * <p>Precondition: a ParRuntime with one registered default Par and an AWAIT_ALL group whose draft
 * is created and run on a separate worker thread with a cancelOn source.
 *
 * <p>Operation sequence: the worker thread declares two blocking members, signals their start, and
 * calls runAll; the test thread completes the cancelOn source while runAll runs.
 *
 * <p>Observation points: each member's terminal result and the group termination. The start wait is
 * bounded at 10 seconds.
 *
 * <p>Assertions: both members end CANCELLED with CANCELLED_BY_CALLER and termination() is CANCELLED
 * with CANCELLED_BY_CALLER.
 *
 * <p>Uncertainty: none; the members acknowledge cancellation through Checkpoints.checkAwait.
 */
public final class ContractTdd012GroupAwaitAllCancelOnTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void cancelOnSourceCancelsUnfinishedMembers() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(4);
        SettableFuture<Object> signal = SettableFuture.create();
        CountDownLatch block = new CountDownLatch(1);
        try (ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("exec-012"), executor)
                .defaultPar(ParId.of("exec-012"))
                .build()) {
            Par par = runtime.defaultPar();
            CountDownLatch started = new CountDownLatch(2);
            AtomicReference<TaskGroupResult<Void>> resultRef = new AtomicReference<>();
            AtomicReference<Throwable> errorRef = new AtomicReference<>();

            Thread worker = new Thread(
                    () -> {
                        try {
                            TaskGroupResult<Void> result = runtime.group("CONTRACT-TDD-012", Duration.ofSeconds(30))
                                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                                    .cancelOn(signal)
                                    .par(TaskKey.named("m0-012"), par, () -> {
                                        started.countDown();
                                        Checkpoints.checkAwait(block);
                                        return "x";
                                    })
                                    .par(TaskKey.named("m1-012"), par, () -> {
                                        started.countDown();
                                        Checkpoints.checkAwait(block);
                                        return "y";
                                    })
                                    .runAll();
                            resultRef.set(result);
                        } catch (Throwable t) {
                            errorRef.set(t);
                        }
                    },
                    "contract-tdd-012-worker");
            worker.start();

            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            signal.set(null);
            worker.join(10_000L);
            assertThat(worker.isAlive()).isFalse();
            assertThat(errorRef.get()).isNull();

            TaskGroupResult<Void> result = resultRef.get();
            assertThat(result).isNotNull();
            assertThat(result.resultOf("m0-012").termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(result.resultOf("m0-012").cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.CANCELLED_BY_CALLER);
            assertThat(result.resultOf("m1-012").termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
            assertThat(result.resultOf("m1-012").cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.CANCELLED_BY_CALLER);
            assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
            assertThat(result.termination().cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.CANCELLED_BY_CALLER);
        } finally {
            block.countDown();
            executor.shutdownNow();
        }
    }
}
