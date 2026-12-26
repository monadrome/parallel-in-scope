package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

/** Immutable declaration. Only admission supplies the parent for inherited bindings. */
final class ScopeBindings {
    static final ScopeBindings INHERIT = new ScopeBindings(true, ScopeContext.empty());

    private final boolean inherit;
    private final ScopeContext bindings;

    private ScopeBindings(boolean inherit, ScopeContext bindings) {
        this.inherit = inherit;
        this.bindings = bindings;
    }

    /**
     * Discards any earlier declarations and bypasses parent lookup on resolution.
     *
     * @throws NullPointerException if the context is null
     */
    static ScopeBindings replace(ScopeContext context) {
        return new ScopeBindings(false, checkNotNull(context, "context cannot be null"));
    }

    /**
     * A later declaration of the same key wins, whether or not there is a parent.
     *
     * @throws NullPointerException if the key or value is null
     */
    <T> ScopeBindings where(ScopeLocal<T> key, T value) {
        return new ScopeBindings(inherit, bindings.with(key, value));
    }

    /** Resolves against the enclosing task, or against the group for a member or combine. */
    ScopeContext resolve(ScopeContext parent) {
        return inherit ? parent.overlay(bindings) : bindings;
    }
}
