package io.github.monadrome.parallelinscope.consumer;

import com.google.common.util.concurrent.ForwardingListenableFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListenableScheduledFuture;
import io.github.monadrome.parallelinscope.GroupStart;
import io.github.monadrome.parallelinscope.GroupStep;
import io.github.monadrome.parallelinscope.GroupValues;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.TaskKey;
import java.util.concurrent.Delayed;
import java.util.concurrent.Executor;
import java.util.concurrent.RunnableScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0147")
class C0147ReentrantAdoptionContractTest extends ScopedBatchFixture {
    @Test
    void advancingDuringPeriodicityCheckLeavesOnlyTheInnerStep() throws Exception {
        runInRuntime((p, child, pool) -> adoption(p));
    }

    private static class Probe extends ForwardingListenableFuture.SimpleForwardingListenableFuture<Integer>
            implements RunnableScheduledFuture<Integer> {
        final AtomicInteger listeners = new AtomicInteger();
        final AtomicInteger queries = new AtomicInteger();
        final Runnable duringQuery;

        Probe(Runnable duringQuery) {
            super(Futures.immediateFuture(42));
            this.duringQuery = duringQuery;
        }

        @Override
        public boolean isPeriodic() {
            if (queries.incrementAndGet() == 1) duringQuery.run();
            return false;
        }

        @Override
        public void addListener(Runnable listener, Executor executor) {
            listeners.incrementAndGet();
            super.addListener(listener, executor);
        }

        @Override
        public void run() {}

        @Override
        public long getDelay(TimeUnit unit) {
            return 0L;
        }

        @Override
        public int compareTo(Delayed other) {
            return 0;
        }
    }

    private static final class ScheduledProbe extends Probe implements ListenableScheduledFuture<Integer> {
        ScheduledProbe() {
            super(() -> {});
        }
    }

    private static void adoption(Par p) {
        TaskKey<Integer> inner = TaskKey.named("inner"), outer = TaskKey.named("outer");
        GroupStart stage = p.runtime().group("adoption", LIMIT);
        ScheduledProbe scheduled = new ScheduledProbe();
        expect(UnsupportedOperationException.class, () -> stage.adopt(outer, scheduled));
        expect(UnsupportedOperationException.class, () -> stage.adopt(outer, p, scheduled));
        AtomicReference<GroupStep> advanced = new AtomicReference<>();
        Probe probe = new Probe(() -> advanced.set(stage.par(inner, p, () -> 6)));
        ListenableFuture<Integer> general = probe;
        expect(IllegalStateException.class, () -> stage.adopt(outer, p, general));
        check(probe.queries.get() > 0 && advanced.get() != null, "reentrant declaration");
        expect(IllegalStateException.class, () -> stage.adopt(outer, (Par) null, general));
        expect(UnsupportedOperationException.class, () -> stage.adopt(outer, scheduled));
        expect(UnsupportedOperationException.class, () -> stage.adopt(outer, p, scheduled));
        GroupValues only = advanced.get().runAll().valuesOrThrow();
        eq(1, only.size());
        eq(6, only.valueOf(inner));
        eq(0, probe.listeners.get());
        eq(0, scheduled.listeners.get());
    }
}
