package io.github.monadrome.parallelinscope;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.errorprone.annotations.CheckReturnValue;
import java.time.Duration;

/**
 * Settings a batch and a group share before work is declared. A helper can accept
 * {@code ScopeStart<?>} to configure either kind of scope. To continue the original
 * chain, return the concrete stage.
 *
 * <pre>{@code
 * static <S extends ScopeStart<S>> S forRequest(S start, ScopeContext inputs) {
 *     return start.baseContext(inputs).closeGrace(Duration.ofMillis(50));
 * }
 * }</pre>
 *
 * <p>The last of {@code inheritAll}, {@code inheritNone}, {@code inheritOnly},
 * {@code inheritExcept} and {@code baseContext} chooses the base. Each {@code binding} adds
 * a local override independently. Inheritance keeps the original owner's access limits.
 *
 * <p>Each method updates and returns the same stage. Calls must come from the creating
 * thread and precede the first member, mapping or terminal call. An invalid argument leaves
 * the stage unchanged. Settings take effect at admission. Library implementations only.
 *
 * @param <S> the exact stage that can declare work, {@link BatchStart} or {@link GroupStart}
 */
@CheckReturnValue
public interface ScopeStart<S extends ScopeStart<S>> {
    /**
     * Declares a non-null value shared by reference. The last binding for a key wins.
     * Explicit values override every base, regardless of call order. Batch mappers and
     * their combine share these inputs. Group members and the group combine each start
     * from these inputs and may override them with {@link TaskOptions}. Adopted producers
     * keep their original environment.
     *
     * @param <T> the value type associated with the key
     * @param key the identity used for lookup
     * @param value the non-null object to share with tasks
     * @return this stage
     * @throws NullPointerException if the key or value is null
     * @throws IllegalStateException if stale or called on another thread
     */
    @CanIgnoreReturnValue
    <T> S binding(ScopeLocal<T> key, T value);

    /**
     * Uses all bindings from the immediate parent at admission (the default).
     *
     * @return this stage
     * @throws IllegalStateException if stale or called on another thread
     */
    @CanIgnoreReturnValue
    S inheritAll();

    /**
     * Ignores parent bindings and keeps all explicit bindings.
     *
     * @return this stage
     * @throws IllegalStateException if stale or called on another thread
     */
    @CanIgnoreReturnValue
    S inheritNone();

    /**
     * Inherits only the listed keys from the immediate parent. No keys means inherit none.
     * Keys are copied now. Duplicates and absent keys have no effect.
     *
     * @param keys the parent keys to include, or no keys to disable inheritance
     * @return this stage
     * @throws NullPointerException if the array or any key is null
     * @throws IllegalStateException if stale or called on another thread
     */
    @CanIgnoreReturnValue
    S inheritOnly(ScopeLocal<?>... keys);

    /**
     * Inherits all keys except those listed. No keys means inherit all.
     * Keys are copied now. Duplicates and absent keys have no effect.
     *
     * @param keys the parent keys to exclude, or no keys to inherit everything
     * @return this stage
     * @throws NullPointerException if the array or any key is null
     * @throws IllegalStateException if stale or called on another thread
     */
    @CanIgnoreReturnValue
    S inheritExcept(ScopeLocal<?>... keys);

    /**
     * Uses a detached snapshot in place of inheritance. The receiving scope owns these
     * bindings. Its explicit bindings still take precedence.
     *
     * @param context the snapshot to use instead of the immediate parent
     * @return this stage
     * @throws NullPointerException if the context is null
     * @throws IllegalStateException if stale or called on another thread
     */
    @CanIgnoreReturnValue
    S baseContext(ScopeContext context);

    /**
     * Revokes this scope's own bindings after bounded cleanup, before the terminal call
     * returns or throws. This includes bindings declared on its tasks. Inherited grants
     * retain their original lifetime. Cancellation alone leaves access intact.
     * By default even a task that outlives cleanup can read its inputs through user exit.
     * Closing never invalidates previously read objects or saved snapshots.
     *
     * @return this stage
     * @throws IllegalStateException if stale or called on another thread
     */
    @CanIgnoreReturnValue
    S revokeBindingsOnClose();

    /**
     * Sets the bounded wait for execution exit after results settle. Zero skips waiting.
     * By default the wait uses the remaining execution budget, which can be zero at the
     * deadline. An explicit wait does not extend that deadline. Waiting preserves interruption.
     *
     * @param grace the cleanup budget, which may be zero
     * @return this stage, for chaining
     * @throws NullPointerException if grace is null
     * @throws IllegalArgumentException if grace is negative
     * @throws IllegalStateException if stale or called on another thread
     */
    @CanIgnoreReturnValue
    S closeGrace(Duration grace);

    /**
     * Requests interrupting cancellation when the caller-owned signal completes in any way.
     * Nonempty work subscribes at admission before the first execution can start.
     * The library never completes or cancels the signal. Interruption is cooperative.
     *
     * @param signal the caller-owned cancellation source
     * @return this stage, for chaining
     * @throws NullPointerException if signal is null
     * @throws IllegalStateException if stale or called on another thread
     */
    @CanIgnoreReturnValue
    S cancelOn(ListenableFuture<?> signal);

    /**
     * Chooses when the scope decides its outcome. The default is {@link JoinPolicy#FAIL_FAST}.
     * With {@link JoinPolicy#AWAIT_ALL}, an individual failure or direct cancellation lets
     * siblings finish. A combine still requires every result to succeed. Deadlines, parent and
     * request cancellation remain effective. A race has its own decision rule and rejects
     * {@code AWAIT_ALL}. See {@link JoinPolicy} for failure attribution and rejection rules.
     *
     * @param policy the decision rule for this scope
     * @return this stage, for chaining
     * @throws NullPointerException if policy is null
     * @throws IllegalStateException if stale or called on another thread
     */
    @CanIgnoreReturnValue
    S joinPolicy(JoinPolicy policy);
}
