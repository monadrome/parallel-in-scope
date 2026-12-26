package io.github.monadrome.parallelinscope;

import com.google.common.util.concurrent.ListenableFuture;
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
 * <p>Only the terminal operation admits work. It starts the timeout, resolves any enclosing task,
 * snapshots the input and captures the task contexts. A draft retains its inputs until consumed
 * or discarded. Implementations are supplied by the library.
 */
@CheckReturnValue
public interface BatchStart {
    /**
     * Limits submitted, unfinished elements, including queued work. See {@link BatchOptions#parallelism(int)}.
     *
     * @throws IllegalArgumentException if the limit is not positive
     */
    @CanIgnoreReturnValue
    BatchStart parallelism(int limit);

    /**
     * Sets the bounded wait for cleanup after results settle. See {@link BatchOptions#closeGrace(Duration)}.
     *
     * @throws NullPointerException if grace is null
     * @throws IllegalArgumentException if grace is negative
     */
    @CanIgnoreReturnValue
    BatchStart closeGrace(Duration grace);

    /**
     * Cancels admitted work on any completion of the caller-owned signal. See {@link BatchOptions#cancelOn}.
     *
     * @throws NullPointerException if signal is null
     */
    @CanIgnoreReturnValue
    BatchStart cancelOn(ListenableFuture<?> signal);

    /**
     * Sets the element failure policy. See {@link BatchOptions#joinPolicy(JoinPolicy)}.
     *
     * @throws NullPointerException if policy is null
     */
    @CanIgnoreReturnValue
    BatchStart joinPolicy(JoinPolicy policy);

    /**
     * Overrides one application input. Other keys follow the enclosing task at admission
     * unless replaced by {@link #context}. Later bindings of the same key win.
     *
     * @throws NullPointerException if key or value is null
     */
    @CanIgnoreReturnValue
    <T> BatchStart where(ScopeLocal<T> key, T value);

    /**
     * Replaces all inherited and earlier application bindings. Later {@link #where} calls apply on top.
     * Deadlines, cancellation and TTL propagation are unaffected.
     *
     * @throws NullPointerException if context is null
     */
    @CanIgnoreReturnValue
    BatchStart context(ScopeContext context);

    /**
     * Declares the mapping and advances to the execution choices. Retains the collection by
     * reference without reading it. Changes made before the terminal call affect that run.
     * Avoid mutating a non-concurrent collection during the terminal call's shallow copy.
     *
     * @param elements input elements, or null for an empty batch
     * @param function synchronous mapper called at most once per submitted element. A null
     *     return is a successful result.
     * @return the only stage that can now advance this batch
     * @throws NullPointerException if function is null
     */
    <T, R> MappedBatch<R> map(@Nullable Collection<T> elements, Function<? super T, ? extends @Nullable R> function);
}
