package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkArgument;

import com.google.errorprone.annotations.Immutable;
import java.util.NoSuchElementException;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * A typed key for a non-null application input. Declare a key once, typically in a
 * {@code static final} field, and share it with readers. The key never stores request data.
 * Bind it with {@link ScopeStart#binding}, {@link BatchOptions#binding} or {@link TaskOptions#binding}.
 *
 * <p>By default a running task can read its inputs through its own cleanup. With
 * {@link ScopeStart#revokeBindingsOnClose()}, each grant expires when its declaring scope
 * closes, even if a descendant inherited it. An expired override never exposes an older value.
 * See {@link ScopeContext#capture()} for explicit snapshots.
 *
 * @param <T> the value type
 */
@Immutable
public final class ScopeLocal<T> {
    private final String name;

    private ScopeLocal(String name) {
        this.name = name;
    }

    /**
     * Creates a fresh identity key. Use a stable, non-sensitive diagnostic label.
     * Two keys with the same name are independent.
     *
     * @param <T> the value type
     * @param name the diagnostic label
     * @return a new key
     * @throws NullPointerException if name is null
     * @throws IllegalArgumentException if name is blank
     */
    public static <T> ScopeLocal<T> named(String name) {
        Validation.requireName(name, "scope local name");
        checkArgument(
                name.codePoints().anyMatch(c -> !Character.isWhitespace(c) && !Character.isSpaceChar(c)),
                "scope local name cannot be blank");
        return new ScopeLocal<>(name);
    }

    /** Both dynamic and snapshot lookups represent an absent key with null. */
    T requireValue(@Nullable T value) {
        if (value == null) {
            throw new NoSuchElementException("scope local '" + name + "' is unbound, use binding or find");
        }
        return value;
    }

    IllegalStateException revoked() {
        return new IllegalStateException(
                "scope local '" + name + "' is unavailable because its owning scope has closed");
    }

    /**
     * Reads this key in the current task.
     *
     * @return the non-null object bound to this key in the current task
     * @throws NoSuchElementException if unbound, including outside any task
     * @throws IllegalStateException if the owning scope has revoked this binding
     */
    public T get() {
        return requireValue(ResolvedBindings.current().find(this));
    }

    /**
     * Reads once, returning an empty optional only for an unbound key.
     *
     * @return the current binding, or empty when unbound or outside a task
     * @throws IllegalStateException if the owning scope has revoked this binding
     */
    public Optional<T> find() {
        return Optional.ofNullable(ResolvedBindings.current().find(this));
    }
}
