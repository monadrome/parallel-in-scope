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

    static ScopeBindings replace(ScopeContext context) {
        return new ScopeBindings(ImmutableSet.of(), checkNotNull(context, "context cannot be null"));
    }

    <T> ScopeBindings where(ScopeLocal<T> key, T value) {
        return new ScopeBindings(inherited, explicit.with(key, value));
    }

    /**
     * Project both halves of the declaration. A later selection can keep a new explicit
     * binding, but it cannot bring a previously excluded parent binding back.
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
