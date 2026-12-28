package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.MoreExecutors;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class ScopeExecutionTest {
    private static final ScopeLocal<String> REQUEST = ScopeLocal.named("request");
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
                                .binding(REQUEST, "child")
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
                    TaskOptions.timeout(LIMIT).binding(REQUEST, "parent"));

            assertThat(parent.get(5, TimeUnit.SECONDS)).isEqualTo("parent");
            assertThat(attempts)
                    .hasSize(2)
                    .allSatisfy(task -> assertThat(
                                    task.resolvedBindings().snapshot().contains(REQUEST))
                            .isFalse());
            assertThat(REQUEST.find()).isEmpty();
        } finally {
            direct.shutdownNow();
        }
    }

    @Test
    void cancellationAtTheEntryCheckpointReleasesTheCapturedInputs() {
        TaskExecutionContext context = PreparedStates.singleTaskContext("cancelled");
        ScopedCallable<String> task = new ScopedCallable<>(
                context, ResolvedBindings.of(ScopeContext.empty().with(REQUEST, "child")), REQUEST::get);
        context.multiTaskContext().cancellationToken().cancel();

        assertThatThrownBy(task::call).isInstanceOf(LeanCancellationException.class);
        assertThat(task.delegateReleased()).isTrue();
        assertThat(context.resolvedBindings().snapshot().contains(REQUEST)).isFalse();
    }

    @Test
    void aQueuedCancellationReleasesInputsWithoutInstallingThemOnTheWorker() throws Exception {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        try {
            TaskExecutionContext context = PreparedStates.singleTaskContext("queued");
            AtomicBoolean entered = new AtomicBoolean();
            ExecutionPhaseHintFuture<String> task = TaskSubmissions.prepare(
                    context, ResolvedBindings.of(ScopeContext.empty().with(REQUEST, "queued")), () -> {
                        entered.set(true);
                        return REQUEST.get();
                    });

            // The only worker queues and cancels the command before it can dequeue it.
            Thread worker = pool.submit(() -> {
                        task.submitPrepared(pool);
                        assertThat(pool.getQueue()).contains(task);
                        assertThat(context.resolvedBindings().snapshot().contains(REQUEST))
                                .isFalse();
                        assertThat(task.cancel(true)).isTrue();
                        assertThat(task.callableReleased()).isTrue();
                        return Thread.currentThread();
                    })
                    .get(5, TimeUnit.SECONDS);

            Thread reused = pool.submit(() -> {
                        assertThat(REQUEST.find()).isEmpty();
                        return Thread.currentThread();
                    })
                    .get(5, TimeUnit.SECONDS);
            assertThat(reused).isSameAs(worker);
            assertThat(entered).isFalse();
            assertThat(context.resolvedBindings().snapshot().contains(REQUEST)).isFalse();
        } finally {
            pool.shutdownNow();
        }
    }
}
