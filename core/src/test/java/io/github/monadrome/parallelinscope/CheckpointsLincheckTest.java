package io.github.monadrome.parallelinscope;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jetbrains.lincheck.Lincheck;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Lincheck exploration of a cancellation committing while a running task registers a cancellation
 * hook through {@link Checkpoints}.
 *
 * <p>Both registrations add the hook and then re-read the token, while the commit CASes the token
 * and then walks the registered hooks. Each invocation runs one task thread on a fresh scope
 * against one canceller and asserts the outcome every interleaving must reach: the abort runs
 * exactly once, and the blocking adapter ends with a cancellation instead of waiting forever.
 */
@Timeout(120)
public class CheckpointsLincheckTest {

    @Test
    void abortRegisteredRacingCommitRunsExactlyOnce() {
        Lincheck.runConcurrentTest(LincheckModels.INVOCATIONS, LincheckModels.sequentialConsistency(), () -> {
            MultiTaskContext scope = PreparedStates.singleTaskScope("task");
            CancellationToken token = scope.cancellationToken();
            AtomicInteger aborts = new AtomicInteger();

            Thread canceller = new Thread(() -> token.cancel());
            /* The task joins the canceller while its hook is still registered, so every commit lands
             * before execution exit disarms the hook; the canceller starts first so the join waits. */
            Thread task = new Thread(() -> runInTask(scope, () -> {
                Checkpoints.onCancellation(aborts::incrementAndGet);
                join(canceller);
            }));
            canceller.start();
            task.start();
            join(task);

            assertState("token state " + token.state(), token.state() == CancellationToken.State.CANCELLED);
            assertState("abort runs " + aborts.get(), aborts.get() == 1);
        });
    }

    @Test
    void cancelRacingWaitEntryEndsTheWait() {
        Lincheck.runConcurrentTest(LincheckModels.INVOCATIONS, LincheckModels.sequentialConsistency(), () -> {
            MultiTaskContext scope = PreparedStates.singleTaskScope("task");
            CancellationToken token = scope.cancellationToken();
            AtomicReference<Throwable> outcome = new AtomicReference<>();

            Thread task = new Thread(() -> runInTask(scope, () -> {
                try {
                    Checkpoints.checkAwait(new CountDownLatch(1));
                } catch (Throwable failure) {
                    outcome.set(failure);
                }
            }));
            Thread canceller = new Thread(() -> token.cancel());
            task.start();
            canceller.start();
            join(task);
            join(canceller);

            assertState("wait outcome " + outcome.get(), outcome.get() instanceof LeanCancellationException);
        });
    }

    /*
     * Installs a task context on the calling thread directly rather than through ScopedCallable, whose
     * entry checkpoint would throw before the registration when the commit wins first and so hide
     * the interleavings under test. Execution exit still closes the hooks, as ScopedCallable does.
     */
    private static void runInTask(MultiTaskContext scope, Runnable action) {
        TaskExecutionContext context = new TaskExecutionContext(scope, 0, System.nanoTime());
        TaskExecutionContext previous = TaskExecutionContext.install(context);
        try {
            action.run();
        } finally {
            context.closeCancellationHooks();
            TaskExecutionContext.restore(previous);
        }
    }

    private static void join(Thread thread) {
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
    }

    private static void assertState(String invariant, boolean holds) {
        if (!holds) {
            throw new AssertionError(invariant);
        }
    }
}
