package io.github.monadrome.parallelinscope;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.errorprone.annotations.CheckReturnValue;
import java.time.Duration;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Reusable options for {@link Par#batch(BatchOptions)}. Each draft starts with the supplied name,
 * parallelism, application inputs and execution policy.
 *
 * <p>A batch is a fan-out over homogeneous input: its identity is shared by all elements, and its
 * concurrency limit controls the sliding window. The executor decides whether to queue work.
 * {@link #cancelOn(ListenableFuture)} adds an optional caller-owned cancellation input for
 * the whole scope, and {@link #joinPolicy(JoinPolicy)} chooses whether one failed element ends the
 * batch or every element runs to completion.
 *
 * <p>The timeout is a forced explicit choice between {@link #inheritTimeout(String)} and {@link
 * #timeout(String, Duration)}; inheriting requires an enclosing scoped task at the terminal call. Every
 * wither returns a new instance.
 *
 * <p>The last of {@code inheritAll}, {@code inheritNone}, {@code inheritOnly},
 * {@code inheritExcept} and {@code baseContext} chooses the base. Each {@code binding} adds
 * a local override independently. Inheritance keeps the original owner's access limits.
 */
@CheckReturnValue
public final class BatchOptions {
    private final String name;
    private final int parallelism;
    private final @Nullable Duration timeout;
    private final ScopeSettings settings;

    private BatchOptions(String name, int parallelism, @Nullable Duration timeout, ScopeSettings settings) {
        this.name = name;
        this.parallelism = parallelism;
        this.timeout = timeout;
        this.settings = settings;
    }

    private BatchOptions withSettings(ScopeSettings next) {
        return new BatchOptions(name, parallelism, timeout, next);
    }

    /**
     * Returns batch options that inherit the enclosing scope's deadline.
     *
     * @param name the batch name
     * @return options that require an enclosing task at execution time
     * @throws NullPointerException if {@code name} is null
     * @throws IllegalArgumentException if {@code name} is blank
     */
    public static BatchOptions inheritTimeout(String name) {
        return defaults(name, null);
    }

    /**
     * Returns batch options with an explicit timeout for the whole batch.
     *
     * <p>Any positive duration is accepted. One whose deadline does not fit the clock range
     * resolves to the latest representable deadline: it remains a finite execution deadline and
     * still determines the default cleanup budget, never meaning "no deadline".
     *
     * @param name the batch name
     * @param timeout the positive execution timeout
     * @return options with a single timeout shared by all submission windows
     * @throws NullPointerException if {@code name} or {@code timeout} is null
     * @throws IllegalArgumentException if {@code name} is blank, or if {@code timeout} is negative or zero
     */
    public static BatchOptions timeout(String name, Duration timeout) {
        return defaults(name, Validation.requirePositive(timeout, "timeout"));
    }

    private static BatchOptions defaults(String name, @Nullable Duration timeout) {
        return new BatchOptions(
                Validation.requireName(name, "name"), Integer.MAX_VALUE, timeout, ScopeSettings.DEFAULTS);
    }

    /**
     * Returns a copy of these options with the given requested parallelism.
     *
     * @param parallelism the positive limit on submitted, unfinished elements
     * @return a copy with the new limit and all other settings preserved
     * @throws IllegalArgumentException if {@code parallelism} is not positive
     */
    public BatchOptions parallelism(int parallelism) {
        return new BatchOptions(name, Validation.requirePositive(parallelism, "parallelism"), timeout, settings);
    }

    /**
     * Returns a copy with the cleanup budget used by {@link MappedBatch#runAll} after results settle, waiting
     * for direct task executions and their final observations before returning.
     *
     * <p>The budget starts after result convergence. {@link Duration#ZERO} checks exit without
     * waiting. When unset, the budget is derived from the remaining execution deadline. A run that
     * ends at its deadline has no remaining budget: unless a grace was set explicitly, its derived
     * cleanup wait is zero and executions still unwinding are not awaited. A terminal
     * cancellation result can coexist with an execution still closing resources; inspect {@link
     * TaskBatchResult#executionExitConfirmed()} for the frozen direct-execution exit status.
     *
     * @param closeGrace the nonnegative wait budget after results settle
     * @return a copy with an explicit cleanup budget
     * @throws NullPointerException if {@code closeGrace} is null
     * @throws IllegalArgumentException if {@code closeGrace} is negative
     */
    public BatchOptions closeGrace(Duration closeGrace) {
        return withSettings(settings.closeGrace(closeGrace));
    }

    /**
     * Returns a copy that cancels the batch when {@code signal} completes successfully, fails, or
     * is cancelled. The source remains caller-owned: the library never completes or cancels it.
     *
     * <p>Like a deadline or fail-fast, the cancellation interrupts running executions; there is no
     * non-interrupting variant. Interruption is cooperative and does not guarantee that arbitrary
     * IO or user code stops. The source takes effect at execution admission, before
     * any execution can start; an empty batch returns successfully without registering.
     *
     * @param signal the caller-owned completion signal
     * @return a copy that listens to the signal during execution
     * @throws NullPointerException if {@code signal} is null
     */
    public BatchOptions cancelOn(ListenableFuture<?> signal) {
        return withSettings(settings.cancelOn(signal));
    }

    /**
     * Returns a copy with the given join policy; the default is {@link JoinPolicy#FAIL_FAST}.
     *
     * <p>Under {@link JoinPolicy#AWAIT_ALL} a failed element ends only itself: the other elements,
     * including those the sliding window has not submitted yet, run to completion, and the result
     * holds every element's own outcome. The batch deadline and {@link #cancelOn(ListenableFuture)}
     * still cancel every unfinished element. The batch termination is the first failure in input
     * order, which {@link TaskBatchResult#orThrow()} throws.
     *
     * @param joinPolicy how a mapper failure affects the remaining work
     * @return a copy with the selected policy
     * @throws NullPointerException if {@code joinPolicy} is null
     */
    public BatchOptions joinPolicy(JoinPolicy joinPolicy) {
        return withSettings(settings.joinPolicy(joinPolicy));
    }

    /**
     * Declares a non-null value shared by reference. The last binding for a key wins.
     * Explicit values override every base, regardless of call order.
     *
     * @param <T> the value type associated with the key
     * @param key the identity used for lookup
     * @param value the non-null object to share with tasks
     * @return new options with this setting
     * @throws NullPointerException if the key or value is null
     */
    public <T> BatchOptions binding(ScopeLocal<T> key, T value) {
        return withSettings(settings.binding(key, value));
    }

    /**
     * Uses all bindings from the immediate parent at admission (the default).
     *
     * @return new options with this setting
     */
    public BatchOptions inheritAll() {
        return withSettings(settings.inheritAll());
    }

    /**
     * Ignores parent bindings and keeps all explicit bindings.
     *
     * @return new options with this setting
     */
    public BatchOptions inheritNone() {
        return withSettings(settings.inheritNone());
    }

    /**
     * Inherits only the listed keys from the immediate parent. No keys means inherit none.
     * Keys are copied now. Duplicates and absent keys have no effect.
     *
     * @param keys the parent keys to include, or no keys to disable inheritance
     * @return new options with this setting
     * @throws NullPointerException if the array or any key is null
     */
    public BatchOptions inheritOnly(ScopeLocal<?>... keys) {
        return withSettings(settings.inheritOnly(keys));
    }

    /**
     * Inherits all keys except those listed. No keys means inherit all.
     * Keys are copied now. Duplicates and absent keys have no effect.
     *
     * @param keys the parent keys to exclude, or no keys to inherit everything
     * @return new options with this setting
     * @throws NullPointerException if the array or any key is null
     */
    public BatchOptions inheritExcept(ScopeLocal<?>... keys) {
        return withSettings(settings.inheritExcept(keys));
    }

    /**
     * Uses a detached snapshot in place of inheritance. The receiving scope owns these
     * bindings. Its explicit bindings still take precedence.
     *
     * @param context the snapshot to use instead of the immediate parent
     * @return new options with this setting
     * @throws NullPointerException if the context is null
     */
    public BatchOptions baseContext(ScopeContext context) {
        return withSettings(settings.baseContext(context));
    }

    /**
     * Revokes this scope's own bindings after bounded cleanup, before the terminal call
     * returns or throws. This includes bindings declared on its tasks. Inherited grants
     * retain their original lifetime. Cancellation alone leaves access intact.
     * By default even a task that outlives cleanup can read its inputs through user exit.
     * Closing never invalidates previously read objects or saved snapshots.
     *
     * @return new options with this setting
     */
    public BatchOptions revokeBindingsOnClose() {
        return withSettings(settings.revokeBindingsOnClose());
    }

    BindingLifetime openBindings() {
        return settings.openBindings();
    }

    /** Resolves the declaration against the enclosing task at admission. */
    ResolvedBindings resolveContext(ResolvedBindings parent, BindingLifetime owner) {
        return settings.resolveContext(parent, owner);
    }

    /**
     * The batch name; every element of the batch shares it.
     *
     * @return the name shared by the batch elements
     */
    public String name() {
        return name;
    }

    /**
     * Requested parallelism; always positive. The default {@link Integer#MAX_VALUE} places no limit
     * beyond the batch size — the effective limit is the task count. Set a lower value to bound the
     * sliding window.
     *
     * @return the configured limit before capping it at the input size
     */
    public int parallelism() {
        return parallelism;
    }

    /**
     * The explicit execution timeout; empty means the enclosing scope's deadline is inherited.
     *
     * @return the configured timeout, or empty for inheritance
     */
    public Optional<Duration> timeout() {
        return Optional.ofNullable(timeout);
    }

    /**
     * The explicit post-convergence cleanup budget used by {@link MappedBatch#runAll}; empty means the budget
     * is derived from the batch's remaining deadline.
     *
     * @return the explicit grace period, or empty to use the remaining deadline
     */
    public Optional<Duration> closeGrace() {
        return Optional.ofNullable(settings.closeGrace);
    }

    /**
     * The join policy; {@link JoinPolicy#FAIL_FAST} unless set.
     *
     * @return the configured policy, initially {@link JoinPolicy#FAIL_FAST}
     */
    public JoinPolicy joinPolicy() {
        return settings.joinPolicy;
    }

    CancellationToken.@Nullable RequestCancellationLink admitCancellation(CancellationToken token) {
        return settings.admitCancellation(token);
    }

    /** Adapts these options to the kernel carrier of this batch. */
    UnitSpec spec() {
        return new UnitSpec(name, parallelism, timeout);
    }
}
