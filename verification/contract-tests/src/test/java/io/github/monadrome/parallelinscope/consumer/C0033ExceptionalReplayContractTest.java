package io.github.monadrome.parallelinscope.consumer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import com.alibaba.ttl.TransmittableThreadLocal;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * A checked failure ends replay after the body and its finally block, then restores the original worker
 * bindings.
 */
@Tag("C-0033")
class C0033ExceptionalReplayContractTest extends ExecutionContextFixture {

    @Test
    void hooksSurroundExceptionalBodyAndWorkerIsRestored() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        TransmittableThreadLocal<String> hooked = new TransmittableThreadLocal<String>() {
            @Override
            protected void beforeExecute() {
                events.add("before-" + get() + "-" + Checkpoints.remaining().isPresent());
            }

            @Override
            protected void afterExecute() {
                events.add("after-" + get() + "-" + Checkpoints.remaining().isPresent());
            }
        };
        ThreadLocal<String> ordinary = new ThreadLocal<>();
        TransmittableThreadLocal<String> hidden = new TransmittableThreadLocal<>();
        TransmittableThreadLocal<String> added = new TransmittableThreadLocal<>();
        worker.submit(() -> {
                    ordinary.set("worker");
                    hooked.set("worker");
                    hidden.set("worker");
                    context.set(new StringBuilder("worker"));
                })
                .get(WAIT, SECONDS);
        ordinary.set("caller");
        hooked.set("caller");
        context.set(new StringBuilder("caller"));
        IOException failure = new IOException("member");
        AtomicInteger combines = new AtomicInteger();
        try (ParRuntime rt = runtime(worker, direct)) {
            TaskKey<String> key = TaskKey.named("member");
            TaskGroupResult<Integer> result = rt.group("failed", BUDGET)
                    .par(key, rt.defaultPar(), () -> {
                        try {
                            events.add("body-" + hooked.get() + "-"
                                    + Checkpoints.remaining().isPresent());
                            assertThat(ordinary.get()).isEqualTo("worker");
                            assertThat(hidden.get()).isNull();
                            assertThat(stamp(1)).isEqualTo("caller1");
                            context.remove();
                            hidden.set("task");
                            added.set("task");
                            throw failure;
                        } finally {
                            events.add("finally-" + hooked.get() + "-"
                                    + Checkpoints.remaining().isPresent());
                        }
                    })
                    .combine(TaskKey.<Integer>named("skip"), rt.par(INLINE), values -> combines.incrementAndGet())
                    .runAll();
            userFailure(result.resultOf(key), result.members().get("member"), failure);
            cancelled(result.terminalResult(), CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
            neverStarted(result.terminal());
            assertThat(combines.get()).isZero();
            worker.submit(() -> {
                        assertThat(hooked.get()).isEqualTo("worker");
                        assertThat(hidden.get()).isEqualTo("worker");
                        assertThat(context.get().toString()).isEqualTo("worker");
                        assertThat(added.get()).isNull();
                        assertThat(Checkpoints.remaining()).isEmpty();
                    })
                    .get(WAIT, SECONDS);
            assertThat(events)
                    .containsExactly(
                            "before-caller-false", "body-caller-true", "finally-caller-true", "after-caller-false");
        } finally {
            hooked.remove();
            ordinary.remove();
        }
    }
}
