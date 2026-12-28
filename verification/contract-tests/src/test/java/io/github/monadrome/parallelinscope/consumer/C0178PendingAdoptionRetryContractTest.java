package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.GroupStep;
import io.github.monadrome.parallelinscope.GroupValues;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Tag("C-0178")
class C0178PendingAdoptionRetryContractTest {
    private static final class EqualFuture extends SimpleForwardingListenableFuture<String> {
        EqualFuture(ListenableFuture<String> delegate) {
            super(delegate);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof EqualFuture;
        }

        @Override
        public int hashCode() {
            return 1;
        }
    }

    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void rejectsIdentityWithoutConsumingStageOrSecondKey() {
        try (ParRuntime runtime = ParRuntime.builder().build()) {
            SettableFuture<String> firstDelegate = SettableFuture.create();
            SettableFuture<String> secondDelegate = SettableFuture.create();
            EqualFuture first = new EqualFuture(firstDelegate);
            EqualFuture second = new EqualFuture(secondDelegate);
            assertEquals(first, second);
            assertNotSame(first, second);
            TaskKey<String> firstKey = TaskKey.named("first");
            TaskKey<String> secondKey = TaskKey.named("second");
            GroupStep draft = runtime.group("identity", Duration.ofSeconds(10)).adopt(firstKey, first);

            assertThrows(IllegalArgumentException.class, () -> draft.adopt(secondKey, first));
            GroupStep executable = draft.adopt(secondKey, second);
            firstDelegate.set("one");
            secondDelegate.set("two");
            TaskGroupResult<Void> result = executable.runAll();

            assertTrue(result.termination().successful());
            GroupValues values = result.valuesOrThrow();
            assertEquals(2, values.size());
            assertEquals("one", values.valueOf(firstKey));
            assertEquals("two", values.valueOf(secondKey));
        }
    }
}
