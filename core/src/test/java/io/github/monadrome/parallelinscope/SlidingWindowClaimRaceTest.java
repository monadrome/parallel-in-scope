package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import java.util.AbstractList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Regression for the claim-range race (independent K3 review, F-K3-1).
 *
 * <p>The claim loop tests {@code nextIndex.get() < size} and then claims with
 * {@code nextIndex.getAndIncrement()} as two separate atomic operations. The cancellation path's
 * {@code nextIndex.getAndSet(size)} can land between them, so the increment observes the phantom
 * index {@code size}. Without a range guard, {@code tasks.get(size)} is out of bounds: the
 * {@link IndexOutOfBoundsException} escapes into the completing thread's Guava listener, which
 * catches it and only logs a misleading SEVERE. Throwing would therefore be swallowed, so the list
 * records every index it is asked for and the test asserts none reached {@code size}.
 *
 * <p>No application callback separates the range check and the increment. This test samples that
 * interval with concurrent cancellation. A separate debugger probe in the task preparation PIT
 * audit pauses the worker between the two operations to force the same interleaving.
 */
class SlidingWindowClaimRaceTest {

    private static final int ROUNDS = 3000;
    private static final int SIZE = 32;

    @Test
    void concurrentCancellationNeverClaimsAnIndexPastTheEnd() throws Exception {
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(Executors.newFixedThreadPool(4));
        try {
            for (int round = 0; round < ROUNDS; round++) {
                IndexRecordingList tasks = new IndexRecordingList(PreparedStates.indexFutures(SIZE));
                MultiTaskContext unit = PreparedStates.windowUnit("batch", 1, SIZE);
                SlidingWindowSubmitter<Integer> submitter = new SlidingWindowSubmitter<>(workers, unit);
                TaskBatch<Integer> batch = submitter.submitAll(tasks, submitter.viewsFor(tasks));

                batch.submitCanceller().cancel(true);

                assertThat(tasks.maxIndexSeen())
                        .as("round %s must not claim the phantom index past the element list", round)
                        .isLessThan(SIZE);
            }
        } finally {
            workers.shutdownNow();
        }
    }

    /** Records the largest index asked for, so an out-of-range read cannot hide in a listener. */
    private static final class IndexRecordingList extends AbstractList<ExecutionPhaseHintFuture<Integer>> {
        private final List<ExecutionPhaseHintFuture<Integer>> delegate;
        private final AtomicInteger maxIndexSeen = new AtomicInteger(-1);

        IndexRecordingList(List<ExecutionPhaseHintFuture<Integer>> delegate) {
            this.delegate = delegate;
        }

        @Override
        public ExecutionPhaseHintFuture<Integer> get(int index) {
            maxIndexSeen.accumulateAndGet(index, Math::max);
            return delegate.get(index);
        }

        @Override
        public int size() {
            return delegate.size();
        }

        int maxIndexSeen() {
            return maxIndexSeen.get();
        }
    }
}
