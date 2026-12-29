package io.github.monadrome.parallelinscope;

import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.errorprone.annotations.CheckReturnValue;
import java.time.Duration;
import java.util.Collection;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * First stage of a single-use batch obtained from {@link Par#batch(String, Duration)},
 * {@link Par#batchInheriting} or {@link Par#batch(BatchOptions)}.
 *
 * <p>Configuration methods update this draft and return the same stage. Reuse {@link BatchOptions}
 * to start independent batches. Use every stage on the thread that created the draft. All methods
 * throw {@link IllegalStateException} on another thread or after advancing this stage. Invalid
 * declarations leave it usable.
 *
 * <p>Only the terminal operation admits work and resolves any enclosing task. For nonempty
 * input, the batch timeout starts after the initial size check and includes copying the elements.
 * An inherited deadline keeps running throughout. A draft retains its inputs until consumed or
 * discarded. Implementations are supplied by the library.
 */
@CheckReturnValue
public interface BatchStart extends ScopeStart<BatchStart> {
    /**
     * Limits submitted, unfinished elements, including queued work. See {@link BatchOptions#parallelism(int)}.
     *
     * @param limit the positive limit for this batch, including queued work
     * @return this declaration with the limit set
     * @throws IllegalArgumentException if the limit is not positive
     */
    @CanIgnoreReturnValue
    BatchStart parallelism(int limit);

    /**
     * Declares the mapping and advances to the execution choices. Retains the collection by
     * reference without reading it. Changes made before the terminal call affect that run.
     * Avoid mutating a non-concurrent collection during the terminal call's shallow copy.
     *
     * @param <T> the input element type
     * @param <R> the mapped value type
     * @param elements input elements, or null for an empty batch
     * @param function synchronous mapper called at most once per submitted element. A null
     *     return is a successful result.
     * @return the only stage that can now advance this batch
     * @throws NullPointerException if function is null
     */
    <T, R> MappedBatch<R> map(@Nullable Collection<T> elements, Function<? super T, ? extends @Nullable R> function);
}
