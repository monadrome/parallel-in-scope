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
 */
@CheckReturnValue
public final class TaskOptions {
    private static final TaskOptions INHERITED = new TaskOptions(null, ScopeBindings.INHERIT);

    private final @Nullable Duration timeout;

    private final ScopeBindings bindings;

    private TaskOptions(@Nullable Duration timeout, ScopeBindings bindings) {
        this.bindings = bindings;
        this.timeout = timeout;
    }

    /** Returns options whose deadline is inherited from the enclosing scope. */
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
     * @throws NullPointerException if {@code timeout} is null
     * @throws IllegalArgumentException if {@code timeout} is negative or zero
     */
    public static TaskOptions timeout(Duration timeout) {
        return new TaskOptions(Validation.requirePositive(timeout, "timeout"), ScopeBindings.INHERIT);
    }

    /**
     * Returns new options overriding one application input for this member or terminal combine only.
     * This can add an excluded key. The active selection or snapshot still applies to other keys.
     * A later binding of the same key wins. Values are shared by reference.
     *
     * @throws NullPointerException if the key or value is null
     */
    public <T> TaskOptions where(ScopeLocal<T> key, T value) {
        return new TaskOptions(timeout, bindings.where(key, value));
    }

    /**
     * Removes one application input for this member or terminal combine only.
     * An earlier override and the group's value are both excluded at admission.
     * See {@link ScopeStart#without} for ordering.
     *
     * @param key the input to remove
     * @return a copy with the narrowed input declaration
     * @throws NullPointerException if the key is null
     */
    public TaskOptions without(ScopeLocal<?> key) {
        return new TaskOptions(timeout, bindings.without(key));
    }

    /**
     * Returns new options replacing inherited and earlier application bindings with
     * {@code context} for this member or terminal combine only. Later {@link #where} calls apply on top.
     * Deadlines, cancellation and TTL propagation are unchanged.
     *
     * @throws NullPointerException if the context is null
     */
    public TaskOptions context(ScopeContext context) {
        return new TaskOptions(timeout, ScopeBindings.replace(context));
    }

    /**
     * Returns new options keeping only the listed inputs so far. Inherited bindings come
     * from the group at admission. See {@link ScopeStart#selectInputs} for ordering.
     *
     * @param keys the inputs to keep, in any order
     * @return a copy with the narrowed input declaration
     * @throws NullPointerException if the array or any key is null
     */
    public TaskOptions selectInputs(ScopeLocal<?>... keys) {
        return new TaskOptions(timeout, bindings.selectInputs(keys));
    }

    /** Resolves the declaration against the group at admission. */
    ScopeContext resolveContext(ScopeContext parent) {
        return bindings.resolve(parent);
    }

    /** The explicit execution timeout; empty means the enclosing scope's deadline is inherited. */
    public Optional<Duration> timeout() {
        return Optional.ofNullable(timeout);
    }

    /** Adapts this policy to the kernel carrier of the task named {@code name}. */
    UnitSpec spec(String name) {
        return new UnitSpec(name, 1, timeout);
    }
}
