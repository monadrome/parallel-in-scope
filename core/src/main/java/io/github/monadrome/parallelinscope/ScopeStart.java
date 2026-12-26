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
 *     return start.context(inputs).closeGrace(Duration.ofMillis(50));
 * }
 * }</pre>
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
     * Binds one application input, including for the terminal combine. Later bindings of
     * the same key win. Other inputs follow the current selection or snapshot. Adopted work
     * keeps its original environment.
     *
     * @param <T> the value type
     * @param key the identity shared with the reader
     * @param value the input shared by reference
     * @return this stage, for chaining
     * @throws NullPointerException if key or value is null
     * @throws IllegalStateException if stale or called on another thread
     */
    @CanIgnoreReturnValue
    <T> S where(ScopeLocal<T> key, T value);

    /**
     * Removes one application input, including any value inherited at admission. Removing
     * an override leaves the key unbound. A later {@link #selectInputs} cannot restore it,
     * but {@link #where} or {@link #context} can supply a new binding.
     *
     * @param key the input to remove
     * @return this stage, for chaining
     * @throws NullPointerException if the key is null
     * @throws IllegalStateException if stale or called on another thread
     */
    @CanIgnoreReturnValue
    S without(ScopeLocal<?> key);

    /**
     * Replaces earlier and inherited application inputs. Later {@link #where} calls apply
     * on top. Deadlines, cancellation, TTL propagation and adopted work are unaffected.
     *
     * @param context the replacement snapshot
     * @return this stage, for chaining
     * @throws NullPointerException if context is null
     * @throws IllegalStateException if stale or called on another thread
     */
    @CanIgnoreReturnValue
    S context(ScopeContext context);

    /**
     * Keeps only the listed application inputs, including earlier overrides. The enclosing
     * task supplies inherited values at admission. Missing keys and duplicates are ignored.
     * No keys means no inputs. Later {@link #where} calls can add new bindings. A second
     * selection cannot restore an excluded input. The keys are copied immediately.
     *
     * @param keys the inputs to keep, in any order
     * @return this stage, for chaining
     * @throws NullPointerException if the array or any key is null
     * @throws IllegalStateException if stale or called on another thread
     */
    @CanIgnoreReturnValue
    S selectInputs(ScopeLocal<?>... keys);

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
