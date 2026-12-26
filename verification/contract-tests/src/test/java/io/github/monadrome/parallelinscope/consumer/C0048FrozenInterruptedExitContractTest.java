package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_CALLER;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.GroupStart;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Each direct position can outlive zero-grace cleanup. Its frozen observation stays absent after exit. */
@Tag("C-0048")
class C0048FrozenInterruptedExitContractTest extends WindowFixture {

    @Test
    void interruptedExecutionOutlivesFrozenResult() throws Exception {
        ParRuntime runtime = runtime(worker);
        Par par = runtime.defaultPar();
        Par inline = runtime.par(ParId.of("inline"));
        for (String position : List.of("element", "member", "batch terminal", "group terminal")) {
            HeldExecution held = new HeldExecution();
            SettableFuture<Void> signal = SettableFuture.create();
            BatchOptions request = options(1).cancelOn(signal).closeGrace(Duration.ZERO);
            Future<Runnable> call = caller.submit(() -> {
                if (position.equals("element")) {
                    TaskBatchResult<Integer> r =
                            par.batch(request).map(List.of(1), i -> held.run()).runAll();
                    return () -> {
                        cancelled(r.termination(), CANCELLED_BY_CALLER);
                        cancelled(r.results().get(0), CANCELLED_BY_PARENT_SCOPE);
                        assertFalse(r.executionExitConfirmed());
                        assertNull(r.completions().get(0));
                    };
                }
                if (position.equals("batch terminal")) {
                    BatchCombinedResult<Integer, Integer> r = inline.batch(request)
                            .map(List.of(1), i -> i)
                            .combine(par, values -> held.run())
                            .runAll();
                    return () -> {
                        cancelled(r.termination(), CANCELLED_BY_CALLER);
                        cancelled(r.terminalResult(), CANCELLED_BY_PARENT_SCOPE);
                        assertFalse(r.executionExitConfirmed());
                        assertNull(r.terminal());
                        assertTrue(r.batchResult().results().get(0).successful());
                    };
                }
                GroupStart start =
                        runtime.group("held", BUDGET).cancelOn(signal).closeGrace(Duration.ZERO);
                if (position.equals("member")) {
                    TaskGroupResult<Void> r = start.par(TaskKey.<Integer>named("member"), par, held::run)
                            .runAll();
                    return () -> {
                        cancelled(r.termination(), CANCELLED_BY_CALLER);
                        cancelled(r.resultAt(0), CANCELLED_BY_PARENT_SCOPE);
                        assertFalse(r.executionExitConfirmed());
                        assertFalse(r.members().containsKey("member"));
                    };
                }
                TaskGroupResult<Integer> r = start.par(TaskKey.<Integer>named("member"), inline, () -> 1)
                        .combine(TaskKey.<Integer>named("terminal"), par, values -> held.run())
                        .runAll();
                return () -> {
                    cancelled(r.termination(), CANCELLED_BY_CALLER);
                    cancelled(r.terminalResult(), CANCELLED_BY_PARENT_SCOPE);
                    assertFalse(r.executionExitConfirmed());
                    assertNull(r.terminal());
                    assertTrue(r.resultAt(0).successful());
                };
            });
            try {
                await(held.entered, "execution entered");
                assertTrue(signal.setException(new IllegalStateException("request ended")));
                await(held.interrupted, "execution interrupted");
                Runnable checkFrozen = get(call);
                checkFrozen.run();
                held.release.countDown();
                await(held.left, "user execution left");
                get(worker.submit(() -> {}));
                assertTrue(held.acknowledged.get());
                checkFrozen.run();
            } finally {
                held.release.countDown();
            }
        }
    }
}
