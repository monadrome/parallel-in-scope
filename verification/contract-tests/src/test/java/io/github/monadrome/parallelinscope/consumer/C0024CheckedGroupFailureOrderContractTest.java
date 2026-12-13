package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.TaskTermination.Kind.CANCELLED;
import static io.github.monadrome.parallelinscope.TaskTermination.Kind.FAILED;
import static io.github.monadrome.parallelinscope.TaskTermination.Kind.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0024")
class C0024CheckedGroupFailureOrderContractTest {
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

    @AfterEach
    void close() {
        runtime.close();
        workers.shutdownNow();
        direct.shutdownNow();
    }

    // CONTRACT-TDD-010
    @Test
    void groupSelectsFirstDeclaredFailureAheadOfSkippedCombine() {
        TaskKey<Integer> cancelled = TaskKey.named("cancelled");
        TaskKey<Integer> primary = TaskKey.named("primary");
        TaskKey<String> secondary = TaskKey.named("secondary");
        TaskKey<Integer> terminal = TaskKey.named("finish");
        IOException failure = new IOException("checked");
        SettableFuture<Integer> firstFailure = SettableFuture.create();
        AtomicInteger combines = new AtomicInteger();
        TaskGroupResult<Integer> group = runtime.group("selection", BUDGET)
                .joinPolicy(JoinPolicy.AWAIT_ALL)
                .adopt(cancelled, Futures.immediateCancelledFuture())
                .adopt(primary, firstFailure)
                .adopt(secondary, Futures.immediateFailedFuture(new IllegalStateException()))
                .par(TaskKey.<Boolean>named("trigger"), par, () -> firstFailure.setException(failure))
                .combine(terminal, par, values -> combines.incrementAndGet())
                .runAll();
        assertMember(group, 0, cancelled);
        assertMember(group, 1, primary);
        assertMember(group, 2, secondary);
        assertThat(group.failedTaskName()).isEqualTo("primary");
        assertThat(group.termination().kind()).isEqualTo(ScopeTermination.Kind.FAILED);
        assertThat(group.termination().failedTask()).isEqualTo("primary");
        assertThat(group.termination().failure()).isSameAs(failure);
        assertThat(group.failedTaskResult().orElseThrow()).isSameAs(group.resultOf(primary));
        assertThat(group.terminalResult().termination().kind()).isEqualTo(CANCELLED);
        assertThat(group.terminationKindCounts()).isEqualTo(Map.of(SUCCESS, 1, FAILED, 2, CANCELLED, 2));
        assertThat(combines.get()).isZero();
        assertThatThrownBy(group::orThrow)
                .isInstanceOf(CompletionException.class)
                .hasCause(failure)
                .hasMessageContaining("selection")
                .hasMessageContaining("primary");
        assertThatThrownBy(group::valuesOrThrow)
                .isInstanceOf(CompletionException.class)
                .hasCause(failure)
                .hasMessageContaining("selection")
                .hasMessageContaining("primary");
        assertThatThrownBy(group::terminalValueOrThrow)
                .isInstanceOf(CompletionException.class)
                .hasCause(failure)
                .hasMessageContaining("selection")
                .hasMessageContaining("primary");
    }

    private static void assertMember(TaskGroupResult<?> group, int index, TaskKey<?> key) {
        ImmediateResult<?> result = group.resultAt(index);
        String equalName = new String(key.name());
        assertThat(group.resultOf(equalName)).isSameAs(result);
        assertThat(group.results().get(equalName)).isSameAs(result);
        assertThat(group.resultOf(key)).isSameAs(result);
    }
}
