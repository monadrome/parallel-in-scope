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
     * the same key win. Other keys follow the enclosing task at admission unless replaced
     * by {@link #context}. Adopted work keeps its original environment.
     *
     * @throws NullPointerException if key or value is null
     * @throws IllegalStateException if stale or called on another thread
     */
    @CanIgnoreReturnValue
    <T> S where(ScopeLocal<T> key, T value);

    /**
     * Replaces earlier and inherited application inputs. Later {@link #where} calls apply
     * on top. Deadlines, cancellation, TTL propagation and adopted work are unaffected.
     *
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
     * @throws NullPointerException if policy is null
     * @throws IllegalStateException if stale or called on another thread
     */
    @CanIgnoreReturnValue
    S joinPolicy(JoinPolicy policy);
}
