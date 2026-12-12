package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_CALLER;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_MEMBER;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** A later request preserves prior adopted failures or direct cancellation and stops the pending member. */
@Tag("C-0047")
class C0047GroupPriorityBeforeRequestContractTest extends WindowFixture {

    @Test
    void groupPriorityPreservesIndependentMemberOutcomes() throws Exception {
        for (boolean failure : List.of(false, true)) {
            BlockingQueue<Runnable> handoffs = new LinkedBlockingQueue<>();
            ParRuntime runtime = runtime(executor(handoffs::add));
            SettableFuture<Integer> first = SettableFuture.create();
            SettableFuture<Integer> second = SettableFuture.create();
            AtomicInteger pendingEntries = new AtomicInteger();
            SettableFuture<Void> signal = SettableFuture.create();
            RuntimeException firstError = new IllegalArgumentException("first");
            RuntimeException secondError = new IllegalArgumentException("second");
            Future<TaskGroupResult<Void>> call = caller.submit(() -> runtime.group("ordered", BUDGET)
                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                    .cancelOn(signal)
                    .adopt(TaskKey.<Integer>named("first"), first)
                    .adopt(TaskKey.<Integer>named("second"), second)
                    .par(TaskKey.<Integer>named("pending"), runtime.defaultPar(), pendingEntries::incrementAndGet)
                    .runAll());
            Runnable pending = next(handoffs);
            if (failure) {
                assertTrue(second.setException(secondError));
                assertTrue(first.setException(firstError));
            } else {
                assertTrue(first.cancel(false));
                assertTrue(second.set(2));
            }
            assertTrue(signal.set(null));
            pending.run();
            assertEquals(0, pendingEntries.get());
            TaskGroupResult<Void> group = get(call);
            if (failure) {
                assertEquals(ScopeTermination.Kind.FAILED, group.termination().kind());
                assertSame(firstError, group.termination().failureCause().cause());
                assertEquals("first", group.failedTaskName());
                assertSame(
                        firstError,
                        group.failedTaskResult().orElseThrow().failureCause().cause());
                assertSame(firstError, group.resultOf("first").failureCause().cause());
                assertSame(secondError, group.resultOf("second").failureCause().cause());
            } else {
                cancelled(group.termination(), CANCELLED_BY_MEMBER);
                assertEquals("first", group.termination().cancellationReason().source());
                cancelled(group.resultOf("first"), CANCELLED_BY_CALLER);
                assertEquals(2, group.resultOf("second").valueOrThrow());
            }
            cancelled(group.resultOf("pending"), CANCELLED_BY_PARENT_SCOPE);
            for (String name : List.of("first", "second", "pending")) {
                sameObservation(group.resultOf(name), group.members().get(name));
            }
        }
    }
}
