package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.GroupStep;
import io.github.monadrome.parallelinscope.TaskKey;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0157")
class C0157AbandonedSourceCancellationContractTest extends AbandonedSourceFixture {
    @Test
    @DisplayName("CONTRACT-TDD-016 A cancellation error preserves startup failure and sibling cancellation")
    void continueAbandonmentAfterCancellationError() {
        AssertionError cleanup = new AssertionError("cancel");
        AtomicBoolean cancellationAttempted = new AtomicBoolean();
        SettableFuture<String> pending = SettableFuture.create();
        ListenableFuture<String> faulty = new SimpleForwardingListenableFuture<String>(pending) {
            @Override
            public boolean cancel(boolean interrupt) {
                cancellationAttempted.set(true);
                throw cleanup;
            }
        };
        SettableFuture<String> sibling = SettableFuture.create();
        try {
            GroupStep group =
                    failingStart().adopt(TaskKey.named("faulty"), faulty).adopt(TaskKey.named("sibling"), sibling);
            assertThatThrownBy(group::runAll).isSameAs(startup);
            assertThat(cancellationAttempted.get()).isTrue();
            assertThat(sibling.isCancelled()).isTrue();
        } finally {
            pending.set("settled");
            sibling.cancel(false);
        }
    }
}
