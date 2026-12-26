package io.github.monadrome.parallelinscope;

import static com.google.common.util.concurrent.Futures.getDone;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.util.concurrent.ThreadFactoryBuilder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class SlidingWindowProgressTest {

    @Test
    void queuedFirstTaskAndInlineRefillCompleteSubmissionAtWidthOne() throws Exception {
        List<ExecutionPhaseHintFuture<Integer>> tasks = PreparedStates.indexFutures(2);
        ExecutorService driver = Executors.newSingleThreadExecutor(
                new ThreadFactoryBuilder().setDaemon(true).build());
        try {
            driver.submit(() -> {
                        List<Runnable> handoffs = new ArrayList<>();
                        Executor executor = command -> {
                            handoffs.add(command);
                            if (handoffs.size() > 1) {
                                command.run();
                            }
                        };
                        SlidingWindowSubmitter<Integer> window =
                                new SlidingWindowSubmitter<>(executor, PreparedStates.windowUnit("batch", 1, 2));
                        TaskBatch<Integer> batch = window.submitAll(tasks, window.viewsFor(tasks));

                        assertThat(handoffs).containsExactly(tasks.get(0));
                        assertThat(batch.submitCanceller().isDone()).isFalse();
                        assertThat(batch.results()).noneMatch(TaskFuture::isDone);

                        // The refill completes inside execute(), leaving no later completion to settle submission.
                        handoffs.get(0).run();

                        assertThat(handoffs).containsExactly(tasks.get(0), tasks.get(1));
                        assertThat(getDone(batch.submitCanceller())).isEqualTo(1);
                        assertThat(batch.results())
                                .extracting(task -> getDone(task))
                                .containsExactly(0, 1);
                        return null;
                    })
                    .get(3, TimeUnit.SECONDS);
        } finally {
            driver.shutdownNow();
            // A full window may spin without checking interruption. Release its occupied slot.
            tasks.get(0).cancel(true);
            assertThat(driver.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
        }
    }
}
