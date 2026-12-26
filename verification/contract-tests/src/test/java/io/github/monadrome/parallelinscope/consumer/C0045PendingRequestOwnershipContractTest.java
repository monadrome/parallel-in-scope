package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ForwardingListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskKey;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Empty scopes leave a pending request unregistered. Successful nonempty scopes leave it caller-owned. */
@Tag("C-0045")
class C0045PendingRequestOwnershipContractTest extends WindowFixture {

    @Test
    void emptyScopesSkipRegistrationAndSourcesStayCallerOwned() {
        ParRuntime runtime = runtime(direct);
        Par par = runtime.defaultPar();
        SettableFuture<Void> source = SettableFuture.create();
        AtomicInteger registrations = new AtomicInteger();
        var observed = new ForwardingListenableFuture.SimpleForwardingListenableFuture<Void>(source) {
            @Override
            public void addListener(Runnable listener, Executor executor) {
                registrations.incrementAndGet();
                super.addListener(listener, executor);
            }
        };
        assertTrue(par.batch(options(1).cancelOn(observed))
                .map(List.<Integer>of(), i -> i)
                .runAll()
                .termination()
                .successful());
        assertTrue(runtime.group("empty", BUDGET)
                .cancelOn(observed)
                .runAll()
                .termination()
                .successful());
        assertEquals(0, registrations.get());
        assertTrue(par.batch(options(1).cancelOn(observed))
                .map(List.of(1), i -> i)
                .runAll()
                .termination()
                .successful());
        assertTrue(runtime.group("ordinary", BUDGET)
                .cancelOn(observed)
                .par(TaskKey.<Integer>named("member"), par, () -> 1)
                .runAll()
                .termination()
                .successful());
        assertFalse(source.isDone());
        assertTrue(source.set(null));
    }
}
