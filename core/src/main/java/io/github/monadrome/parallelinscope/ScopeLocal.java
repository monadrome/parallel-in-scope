package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.errorprone.annotations.Immutable;
import java.util.NoSuchElementException;

/**
 * A typed key for an application input shared by the tasks in a scope. Keep the same key for
 * declaration and lookup, typically in a {@code static final} field. Each key has its own identity.
 *
 * <p>Bind a value with {@link GroupStart#where}, {@link BatchStart#where}, {@link BatchOptions#where} or
 * {@link TaskOptions#where}. The key has no setter and holds no request data. Only a running
 * library task provides bindings. See {@link ScopeContext} for inheritance and lifetime.
 *
 * @param <T> the non-null value type
 */
@Immutable
public final class ScopeLocal<T> {
    private ScopeLocal() {}

    /** Creates a fresh unbound key, independent of all other keys of the same type. */
    public static <T> ScopeLocal<T> create() {
        return new ScopeLocal<>();
    }

    /**
     * Reads this key in the current task.
     *
     * @throws NoSuchElementException if unbound, including outside any task
     */
    public T get() {
        return ScopeContext.current().get(this);
    }

    /** Whether this key has a value in the current task. */
    public boolean bound() {
        return ScopeContext.current().contains(this);
    }

    /**
     * Returns the bound value or the given fallback without establishing a binding.
     *
     * @throws NullPointerException if the fallback is null, even when bound
     */
    public T orElse(T fallback) {
        checkNotNull(fallback, "fallback cannot be null");
        T value = ScopeContext.current().find(this);
        return value != null ? value : fallback;
    }
}
