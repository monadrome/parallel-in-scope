package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.TaskTermination.Kind.FAILED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0021")
class C0021UserCancellationFailureOrderContractTest {
    private static final Duration BUDGET = Duration.ofSeconds(30);
    private static final ParId DIRECT = ParId.of("direct");
    private static final ParId WORKERS = ParId.of("workers");
    private final ExecutorService direct = MoreExecutors.newDirectExecutorService();
    private final ExecutorService workers = Executors.newFixedThreadPool(2);
    private final ParRuntime runtime = ParRuntime.builder()
            .register(DIRECT, direct)
            .register(WORKERS, workers)
            .build();
    private final Par par = runtime.par(DIRECT);
    private final BatchOptions options = BatchOptions.timeout("batch", BUDGET);

    @AfterEach
    void close() {
        runtime.close();
        workers.shutdownNow();
        direct.shutdownNow();
    }

    // CONTRACT-TDD-004
    @Test
    void userCancellationExceptionIsTheFirstOfTwoFailures() {
        CancellationException first = new CancellationException("user");
        TaskBatchResult<Integer> batch = par.batch(options.joinPolicy(JoinPolicy.AWAIT_ALL))
                .<Integer, Integer>map(List.of(0, 1), i -> {
                    if (i == 0) {
                        throw first;
                    }
                    throw new IllegalStateException("later");
                })
                .runAll();
        assertThat(batch.results().get(0).failureCause().kind()).isEqualTo(FailureCause.Kind.USER_CODE_FAILURE);
        assertThat(batch.failedTaskResult().orElseThrow())
                .isSameAs(batch.results().get(0));
        assertThatThrownBy(batch::orThrow).isSameAs(first);
        assertThatThrownBy(batch::valuesOrThrow).isSameAs(first);
        assertThat(batch.terminationKindCounts()).isEqualTo(Map.of(FAILED, 2));
    }
}
