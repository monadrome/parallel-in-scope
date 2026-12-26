package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** A completed signal stops every AWAIT_ALL handoff and cancels every position through its parent scope. */
@Tag("C-0069")
class C0069AwaitAllCompletedSignalContractTest extends InlineAdmissionFixture {

    @Test
    void wc01CompletedCancelOnPreventsEvenTheFirstHandoff() {
        for (String mode : Arrays.asList("success", "failure", "cancellation")) {
            withInlinePar((par, executor) -> {
                SettableFuture<Void> signal = SettableFuture.create();
                switch (mode) {
                    case "success":
                        signal.set(null);
                        break;
                    case "failure":
                        signal.setException(new IllegalStateException("signal failed"));
                        break;
                    case "cancellation":
                        signal.cancel(false);
                        break;
                    default:
                        throw new AssertionError(mode);
                }

                AtomicInteger entries = new AtomicInteger();
                TaskBatchResult<Integer> batch = par.batch(options("wc01", 3)
                                .joinPolicy(JoinPolicy.AWAIT_ALL)
                                .cancelOn(signal))
                        .map(INPUT, value -> {
                            entries.incrementAndGet();
                            return value;
                        })
                        .runAll();

                assertEquals(0, executor.submissions.get(), mode);
                assertEquals(0, entries.get(), mode);
                assertEquals(
                        ScopeTermination.Kind.CANCELLED, batch.termination().kind(), mode);
                assertEquals(
                        CancellationReason.Kind.CANCELLED_BY_CALLER,
                        batch.termination().cancellationReason().kind(),
                        mode);
                assertEquals(INPUT.size(), batch.results().size(), mode);
                for (ImmediateResult<Integer> position : batch.results()) {
                    assertCancelled(position, CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
                }
            });
        }
    }
}

/** Counts executor handoffs independently of mapper entry during inline execution. */
abstract class InlineAdmissionFixture {
    static final List<Integer> INPUT = Arrays.asList(0, 1, 2, 3, 4);

    // Count each handoff before running the command, even if it skips the mapper.
    // Forward only execute and lifecycle operations so inherited submit methods
    // from AbstractExecutorService also pass through the counting boundary.
    static final class InlineExecutor extends java.util.concurrent.AbstractExecutorService {
        private final ExecutorService direct = MoreExecutors.newDirectExecutorService();
        final AtomicInteger submissions = new AtomicInteger();

        @Override
        public void execute(Runnable command) {
            submissions.incrementAndGet();
            direct.execute(command);
        }

        @Override
        public void shutdown() {
            direct.shutdown();
        }

        @Override
        public List<Runnable> shutdownNow() {
            return direct.shutdownNow();
        }

        @Override
        public boolean isShutdown() {
            return direct.isShutdown();
        }

        @Override
        public boolean isTerminated() {
            return direct.isTerminated();
        }

        @Override
        public boolean awaitTermination(long timeout, java.util.concurrent.TimeUnit unit) throws InterruptedException {
            return direct.awaitTermination(timeout, unit);
        }
    }

    static void withInlinePar(BiConsumer<Par, InlineExecutor> check) {
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
            InlineExecutor executor = new InlineExecutor();
            try {
                ParId id = ParId.of("releasecheck");
                try (ParRuntime runtime = ParRuntime.builder()
                        .register(id, executor)
                        .defaultPar(id)
                        .build()) {
                    check.accept(runtime.defaultPar(), executor);
                }
            } finally {
                executor.shutdownNow();
            }
        });
    }

    static BatchOptions options(String name, int parallelism) {
        return BatchOptions.timeout(name, Duration.ofMinutes(1)).parallelism(parallelism);
    }

    static void assertCancelled(ImmediateResult<?> result, CancellationReason.Kind expected) {
        assertEquals(TaskTermination.Kind.CANCELLED, result.termination().kind());
        assertEquals(expected, result.cancellationReason().kind());
    }
}
