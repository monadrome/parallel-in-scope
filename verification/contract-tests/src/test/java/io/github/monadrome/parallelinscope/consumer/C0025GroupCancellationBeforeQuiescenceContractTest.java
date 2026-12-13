package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.TaskTermination.Kind.CANCELLED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0025")
class C0025GroupCancellationBeforeQuiescenceContractTest {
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
    private final Par async = runtime.par(WORKERS);

    @AfterEach
    void close() {
        runtime.close();
        workers.shutdownNow();
        direct.shutdownNow();
    }

    // CONTRACT-TDD-012
    @Test
    void groupCancellationCountsMemberWhileItsExitObservationIsMissing() throws Exception {
        TaskKey<String> member = TaskKey.named("busy");
        SettableFuture<Void> signal = SettableFuture.create();
        CountDownLatch release = new CountDownLatch(1);
        try {
            TaskGroupResult<String> group = runtime.group("stopping", BUDGET)
                    .cancelOn(signal)
                    .closeGrace(Duration.ZERO)
                    .par(member, async, () -> {
                        signal.set(null);
                        holdUntilReleased(release);
                        return "late";
                    })
                    .combine(TaskKey.<String>named("finish"), par, values -> "unused")
                    .runAll();
            assertMember(group, 0, member);
            assertThat(group.failedTaskName()).isNull();
            assertThat(group.failedTaskResult()).isEmpty();
            assertThat(group.terminationKindCounts()).isEqualTo(Map.of(CANCELLED, 2));
            assertThatThrownBy(group::orThrow).isInstanceOf(CancellationException.class);
            assertThatThrownBy(group::valuesOrThrow).isInstanceOf(CancellationException.class);
            assertThatThrownBy(group::terminalValueOrThrow).isInstanceOf(CancellationException.class);
            assertThat(group.executionExitConfirmed()).isFalse();
            assertThat(group.unexitedExecutions()).isEqualTo(Map.of("busy", 1));
            assertThat(group.members()).doesNotContainKey("busy");
            release.countDown();
            runtime.close();
            assertThat(runtime.awaitQuiescence(BUDGET)).isTrue();
            assertThat(group.members()).doesNotContainKey("busy");
            assertThat(group.unexitedExecutions()).isEqualTo(Map.of("busy", 1));
        } finally {
            release.countDown();
        }
    }

    private static void holdUntilReleased(CountDownLatch release) {
        if (!Uninterruptibles.awaitUninterruptibly(release, 45, TimeUnit.SECONDS)) {
            throw new AssertionError("fixture release did not arrive");
        }
    }

    private static void assertMember(TaskGroupResult<?> group, int index, TaskKey<?> key) {
        ImmediateResult<?> result = group.resultAt(index);
        String equalName = new String(key.name());
        assertThat(group.resultOf(equalName)).isSameAs(result);
        assertThat(group.results().get(equalName)).isSameAs(result);
        assertThat(group.resultOf(key)).isSameAs(result);
    }
}
