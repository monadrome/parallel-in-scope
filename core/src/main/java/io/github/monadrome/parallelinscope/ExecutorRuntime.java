package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

import com.alibaba.ttl.TtlUnwrap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * Runtime capability record for one supplied executor. Internal to the {@code ParRuntime} package.
 *
 * <p>Capability facts come from the introspectable object's structure, not from class-name guesses
 * or runtime load statistics. A fact that cannot be read yields a conservative answer.
 */
final class ExecutorRuntime {

    private final ExecutorService introspectableExecutor;
    private final ExecutorIdentity identity;

    ExecutorRuntime(ExecutorService suppliedExecutor) {
        this.identity = new ExecutorIdentity(checkNotNull(suppliedExecutor));
        this.introspectableExecutor = TtlUnwrap.unwrap(suppliedExecutor);
    }

    /** Prepared tasks are already listenable futures. Hand them to the registered wrapper as-is. */
    Executor submissionExecutor() {
        return identity.suppliedExecutor();
    }

    /**
     * The object the capability facts are read from: the supplied executor, or the physical
     * executor behind a TTL wrapper. Callers that inspect the pool's structure MUST use this rather
     * than {@link #submissionExecutor()}, whose type may be a wrapper that hides every fact.
     */
    ExecutorService introspectableExecutor() {
        return introspectableExecutor;
    }

    ExecutorIdentity identity() {
        return identity;
    }

    /**
     * Whether the pool behind this executor is a {@link ThreadPoolExecutor}, read through {@link
     * #introspectableExecutor()} so a TTL-wrapped pool still counts.
     */
    boolean threadPoolBacked() {
        return introspectableExecutor instanceof ThreadPoolExecutor;
    }
}
