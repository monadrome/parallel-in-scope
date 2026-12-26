package io.github.monadrome.parallelinscope;

import com.google.errorprone.annotations.Immutable;
import java.util.NoSuchElementException;
import org.jspecify.annotations.Nullable;

/**
 * A typed key for an application input shared by the tasks in a scope. Keep the same key for
 * declaration and lookup, typically in a {@code static final} field. Each key has its own identity.
 *
 * <p>Bind a value with {@link ScopeStart#where}, {@link BatchOptions#where} or
 * {@link TaskOptions#where}. The key has no setter and holds no request data. Only a running
 * library task provides bindings. See {@link ScopeContext} for inheritance and lifetime.
 *
 * @param <T> the non-null value type
 */
@Immutable
public final class ScopeLocal<T> {
    private final @Nullable String name;

    private ScopeLocal(@Nullable String name) {
        this.name = name;
    }

    /** Creates a fresh unbound key, independent of all other keys of the same type. */
    public static <T> ScopeLocal<T> create() {
        return new ScopeLocal<>(null);
    }

    /**
     * Creates a fresh key with a diagnostic name for missing reads. Use a stable, non-sensitive
     * label such as {@code "tenant"}. Two keys with the same name are still independent.
     *
     * @param <T> the value type
     * @param name the diagnostic label
     * @return a new identity key
     * @throws NullPointerException if name is null
     * @throws IllegalArgumentException if {@code name.trim().isEmpty()}
     */
    public static <T> ScopeLocal<T> named(String name) {
        return new ScopeLocal<>(Validation.requireName(name, "scope local name"));
    }

    NoSuchElementException unbound() {
        String key = name == null ? "scope local" : "scope local '" + name + "'";
        return new NoSuchElementException(key + " is unbound, bind it with where or use orElse");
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
        return ScopeContext.current().orElse(this, fallback);
    }
}
