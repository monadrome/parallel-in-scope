package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ForwardingListenableFuture;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.GroupStep;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0220")
class C0220AdoptedCancellationPolicyContractTest {
    @Test
    void attributesMemberCancellationAndControlsSiblingCascade() throws Exception {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ParId id = ParId.of("direct");
        try (ParRuntime runtime = ParRuntime.builder().register(id, direct).build()) {
            for (JoinPolicy policy : JoinPolicy.values()) {
                SettableFuture<Integer> cancelled = SettableFuture.create();
                cancelled.cancel(false);
                SettableFuture<Integer> other = SettableFuture.create();
                AtomicBoolean interrupted = new AtomicBoolean();
                ListenableFuture<Integer> sibling =
                        new ForwardingListenableFuture.SimpleForwardingListenableFuture<Integer>(other) {
                            @Override
                            public boolean cancel(boolean interrupt) {
                                if (interrupt) interrupted.set(true);
                                return super.cancel(interrupt);
                            }
                        };
                TaskKey<Integer> first = TaskKey.named("cancelled");
                TaskKey<Integer> second = TaskKey.named("sibling");
                try {
                    GroupStep draft = runtime.group("adopt", Duration.ofSeconds(8))
                            .joinPolicy(policy)
                            .adopt(first, cancelled);
                    if (policy == JoinPolicy.FAIL_FAST) {
                        draft = draft.adopt(second, sibling);
                    } else {
                        draft = draft.par(second, runtime.par(id), () -> 21);
                    }
                    TaskGroupResult<Void> result = draft.runAll();
                    assertEquals(
                            CancellationReason.Kind.CANCELLED_BY_CALLER,
                            result.resultOf(first).cancellationReason().kind());
                    assertEquals(
                            CancellationReason.Kind.CANCELLED_BY_MEMBER,
                            result.termination().cancellationReason().kind());
                    assertThrows(CancellationException.class, result::valuesOrThrow);
                    if (policy == JoinPolicy.FAIL_FAST) {
                        assertEquals(
                                CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                                result.resultOf(second).cancellationReason().kind());
                        assertTrue(interrupted.get());
                        assertTrue(other.isCancelled());
                    } else {
                        assertEquals(
                                Integer.valueOf(21), result.resultOf(second).valueOrThrow());
                    }
                } finally {
                    other.set(0);
                }
            }
        } finally {
            direct.shutdownNow();
        }
    }
}
