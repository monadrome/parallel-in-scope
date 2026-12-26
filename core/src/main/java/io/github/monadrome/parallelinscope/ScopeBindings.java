package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Sets;
import org.jspecify.annotations.Nullable;

/**
 * A declaration keeps the keys to read from the future parent and the values already known.
 * It never captures the caller or chains back through discarded overrides.
 */
final class ScopeBindings {
    static final ScopeBindings INHERIT = new ScopeBindings(null, ScopeContext.empty());

    /** Null inherits all keys. The empty set inherits none. */
    private final @Nullable ImmutableSet<ScopeLocal<?>> inherited;

    private final ScopeContext explicit;

    private ScopeBindings(@Nullable ImmutableSet<ScopeLocal<?>> inherited, ScopeContext explicit) {
        this.inherited = inherited;
        this.explicit = explicit;
    }

    /**
     * Replace all inherited and explicit inputs with the supplied snapshot.
     *
     * @throws NullPointerException if the context is null
     */
    static ScopeBindings replace(ScopeContext context) {
        return new ScopeBindings(ImmutableSet.of(), checkNotNull(context, "context cannot be null"));
    }

    /**
     * Override the current value of one key, including a key excluded by a previous selection.
     *
     * @throws NullPointerException if the key or value is null
     */
    <T> ScopeBindings where(ScopeLocal<T> key, T value) {
        return new ScopeBindings(inherited, explicit.with(key, value));
    }

    /**
     * Copy the keys immediately and project both halves of the declaration. A later selection
     * can keep a new explicit binding but cannot restore an excluded parent binding.
     *
     * @throws NullPointerException if the key array or any key is null
     */
    ScopeBindings selectInputs(ScopeLocal<?>... keys) {
        ImmutableSet<ScopeLocal<?>> selected = ImmutableSet.copyOf(keys);
        ImmutableSet<ScopeLocal<?>> remaining =
                inherited == null ? selected : ImmutableSet.copyOf(Sets.intersection(inherited, selected));
        return new ScopeBindings(remaining, explicit.project(selected));
    }

    /** Resolve against the enclosing task, or against the group for a member or combine. */
    ScopeContext resolve(ScopeContext parent) {
        ScopeContext base = inherited == null ? parent : parent.project(inherited);
        return base.overlay(explicit);
    }
}
