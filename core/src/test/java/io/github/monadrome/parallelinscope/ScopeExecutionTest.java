package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.util.concurrent.MoreExecutors;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ScopeExecutionTest {
    private static final ScopeLocal<String> REQUEST = ScopeLocal.create();
    private static final ParId POOL = ParId.of("pool");
    private static final Duration LIMIT = Duration.ofSeconds(10);

    @Test
    void anInlineRaceRestoresTheParentAndReleasesInputsAfterFailureAndSuccess() throws Exception {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, direct).build()) {
            Par par = runtime.par(POOL);
            List<TaskExecutionContext> attempts = new ArrayList<>();
            TaskFuture<String> parent = par.submit(
                    "parent",
                    () -> {
                        BatchRaceResult<String> race = par.batchInheriting("race")
                                .parallelism(1)
                                .where(REQUEST, "child")
                                .map(Arrays.asList(1, 2), position -> {
                                    attempts.add(verifyNotNull(TaskExecutionContext.current()));
                                    if (position == 1) {
                                        throw new IllegalStateException(REQUEST.get());
                                    }
                                    return REQUEST.get();
                                })
                                .raceK(1);
                        assertThat(race.results().get(0).throwable())
                                .isInstanceOf(IllegalStateException.class)
                                .hasMessage("child");
                        assertThat(race.winnerValuesOrThrow()).containsExactly("child");
                        return REQUEST.get();
                    },
                    TaskOptions.timeout(LIMIT).where(REQUEST, "parent"));

            assertThat(parent.get(5, TimeUnit.SECONDS)).isEqualTo("parent");
            assertThat(attempts)
                    .hasSize(2)
                    .allSatisfy(task ->
                            assertThat(task.scopeContext().contains(REQUEST)).isFalse());
            assertThat(REQUEST.bound()).isFalse();
        } finally {
            direct.shutdownNow();
        }
    }
}
