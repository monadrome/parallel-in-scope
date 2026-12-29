package io.github.monadrome.parallelinscope;

import com.google.errorprone.annotations.CheckReturnValue;
import java.time.Duration;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Shallowly immutable execution policy for exactly one task — a task-group
 * member, or a terminal combine.
 *
 * <p>A task's name comes from its {@link GroupStart#par} or
 * {@link GroupStep#combine} declaration. A single task has no parallelism to limit. A batch declares
 * {@link BatchOptions}; group-level configuration is declared by {@link ParRuntime#group} and the
 * whole-scope methods on {@link GroupStart}.
 *
 * <p>The timeout is a forced explicit choice between two factories: {@link #inheritTimeout()}
 * declares that the enclosing scope's deadline is inherited, while {@link #timeout(Duration)} sets
 * an explicit one. No third state exists: omitting the choice does not compile, and the two
 * declarations cannot appear together.
 *
 * <p>The last of {@code inheritAll}, {@code inheritNone}, {@code inheritOnly},
 * {@code inheritExcept} and {@code baseContext} chooses the base. Each {@code binding} adds
 * a local override independently. Inheritance keeps the original owner's access limits.
 */
@CheckReturnValue
public final class TaskOptions {
    private static final TaskOptions INHERITED = new TaskOptions(null, BindingSpec.INHERIT);

    private final @Nullable Duration timeout;

    private final BindingSpec bindings;

    private TaskOptions(@Nullable Duration timeout, BindingSpec bindings) {
        this.bindings = bindings;
        this.timeout = timeout;
    }

    /**
     * Returns options whose deadline is inherited from the enclosing scope.
     *
     * @return options with no separate task timeout
     */
    public static TaskOptions inheritTimeout() {
        return INHERITED;
    }

    /**
     * Returns options with an explicit timeout.
     *
     * <p>Any positive duration is accepted. One whose deadline does not fit the clock range
     * resolves to the latest representable deadline, still capped by the enclosing group; it never
     * means "no deadline".
     *
     * @param timeout the positive time limit for this task
     * @return options with a timeout capped by the enclosing deadline
     * @throws NullPointerException if {@code timeout} is null
     * @throws IllegalArgumentException if {@code timeout} is negative or zero
     */
    public static TaskOptions timeout(Duration timeout) {
        return new TaskOptions(Validation.requirePositive(timeout, "timeout"), BindingSpec.INHERIT);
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
    public <T> TaskOptions binding(ScopeLocal<T> key, T value) {
        return new TaskOptions(timeout, bindings.binding(key, value));
    }

    /**
     * Uses all bindings from the immediate parent at admission (the default).
     *
     * @return new options with this setting
     */
    public TaskOptions inheritAll() {
        return new TaskOptions(timeout, bindings.inheritAll());
    }

    /**
     * Ignores parent bindings and keeps all explicit bindings.
     *
     * @return new options with this setting
     */
    public TaskOptions inheritNone() {
        return new TaskOptions(timeout, bindings.inheritNone());
    }

    /**
     * Inherits only the listed keys from the immediate parent. No keys means inherit none.
     * Keys are copied now. Duplicates and absent keys have no effect.
     *
     * @param keys the parent keys to include, or no keys to disable inheritance
     * @return new options with this setting
     * @throws NullPointerException if the array or any key is null
     */
    public TaskOptions inheritOnly(ScopeLocal<?>... keys) {
        return new TaskOptions(timeout, bindings.inheritOnly(keys));
    }

    /**
     * Inherits all keys except those listed. No keys means inherit all.
     * Keys are copied now. Duplicates and absent keys have no effect.
     *
     * @param keys the parent keys to exclude, or no keys to inherit everything
     * @return new options with this setting
     * @throws NullPointerException if the array or any key is null
     */
    public TaskOptions inheritExcept(ScopeLocal<?>... keys) {
        return new TaskOptions(timeout, bindings.inheritExcept(keys));
    }

    /**
     * Uses a detached snapshot in place of inheritance. The receiving scope owns these
     * bindings. Its explicit bindings still take precedence.
     *
     * @param context the snapshot to use instead of the immediate parent
     * @return new options with this setting
     * @throws NullPointerException if the context is null
     */
    public TaskOptions baseContext(ScopeContext context) {
        return new TaskOptions(timeout, bindings.baseContext(context));
    }

    /** Resolves the declaration against the group at admission. */
    ResolvedBindings resolveContext(ResolvedBindings parent, BindingLifetime owner) {
        return bindings.resolveContext(parent, owner);
    }

    /**
     * The explicit execution timeout; empty means the enclosing scope's deadline is inherited.
     *
     * @return the explicit task timeout, or empty for inheritance
     */
    public Optional<Duration> timeout() {
        return Optional.ofNullable(timeout);
    }

    /** Adapts this policy to the kernel carrier of the task named {@code name}. */
    UnitSpec spec(String name) {
        return new UnitSpec(name, 1, timeout);
    }
}
