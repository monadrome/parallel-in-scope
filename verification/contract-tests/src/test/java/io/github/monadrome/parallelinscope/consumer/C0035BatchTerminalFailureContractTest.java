package io.github.monadrome.parallelinscope.consumer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * A throwing terminal runs under replay. Rejection and failed prerequisites both prevent terminal entry.
 */
@Tag("C-0035")
class C0035BatchTerminalFailureContractTest extends ExecutionContextFixture {

    @Test
    void terminalUserFailureIsDistinctFromRejectionAndIneligibility() throws Exception {
        IOException checked = new IOException("combine");
        IllegalStateException element = new IllegalStateException("element");
        RejectedExecutionException refusal = new RejectedExecutionException("executor");
        AtomicInteger entries = new AtomicInteger();
        List<String> cleanup = new CopyOnWriteArrayList<>();
        context.set(new StringBuilder("admission"));
        try (ParRuntime rt = runtime(worker, intercept(command -> {
            throw refusal;
        }))) {
            Par par = rt.defaultPar();
            var failed = par.batch(options(1))
                    .map(List.of(1), i -> i)
                    .combine(par, values -> {
                        entries.incrementAndGet();
                        try {
                            throw checked;
                        } finally {
                            cleanup.add(stamp(1));
                        }
                    })
                    .runAll();
            userFailure(failed.terminalResult(), failed.terminal(), checked);
            assertThat(cleanup).containsExactly("admission1");
            assertThat(worker.submit(() -> context.get() == null).get(WAIT, SECONDS))
                    .isTrue();
            var refused = par.batch(options(1))
                    .map(List.of(1), i -> i)
                    .combine(rt.par(OTHER), values -> entries.incrementAndGet())
                    .runAll();
            rejected(refused.terminalResult(), refusal);
            neverStarted(refused.terminal());
            var skipped = par.batch(options(1).joinPolicy(JoinPolicy.AWAIT_ALL))
                    .map(List.of(1, 2), i -> {
                        if (i == 1) {
                            throw element;
                        }
                        return i;
                    })
                    .combine(par, values -> entries.incrementAndGet())
                    .runAll();
            userFailure(
                    skipped.batchResult().results().get(0),
                    skipped.batchResult().completions().get(0),
                    element);
            assertThat(skipped.batchResult().results().get(1).termination().value())
                    .isEqualTo(2);
            cancelled(skipped.terminalResult(), CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
            neverStarted(skipped.terminal());
            assertThat(entries.get()).isEqualTo(1);
        }
    }
}
