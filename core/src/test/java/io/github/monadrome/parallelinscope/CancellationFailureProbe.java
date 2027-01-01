package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Test cancellation reports without inspecting the contents of a failure. */
final class CancellationFailureProbe {
    private CancellationFailureProbe() {}

    static String additional(Throwable failure) {
        return "Additional cancellation failure of type " + failure.getClass().getName();
    }

    static String listener(Throwable failure) {
        return "CancellationToken state listener failed with "
                + failure.getClass().getName();
    }

    static String settlement(Throwable failure) {
        return "Task settlement failed after interrupt refusal with "
                + failure.getClass().getName();
    }

    /** Both suppression methods lock the Throwable itself. Hold it through the caller's return. */
    static <T> T whileLocked(Throwable failure, Callable<T> action) throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        try {
            synchronized (failure) {
                return executor.submit(action).get(2, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(3, TimeUnit.SECONDS)).isTrue();
        }
    }
}
