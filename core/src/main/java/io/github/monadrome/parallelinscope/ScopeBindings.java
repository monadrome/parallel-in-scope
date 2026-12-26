package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Sets;

/**
 * An immutable choice of base and a separate overlay. Changing the source drops the previous
 * source and keeps every explicit binding. No declaration captures a caller or a live owner.
 */
final class ScopeBindings {
    private interface Source {
        ActiveBindings resolve(ActiveBindings parent, ScopeContext explicit, BindingLifetime owner);
    }

    private static final Source ALL = (parent, explicit, owner) -> parent.project(parent.keys(), explicit, owner);
    static final ScopeBindings INHERIT = new ScopeBindings(ALL, ScopeContext.empty());

    private final Source source;
    private final ScopeContext explicit;

    private ScopeBindings(Source source, ScopeContext explicit) {
        this.source = source;
        this.explicit = explicit;
    }

    <T> ScopeBindings binding(ScopeLocal<T> key, T value) {
        return new ScopeBindings(source, explicit.with(key, value));
    }

    ScopeBindings inheritAll() {
        return new ScopeBindings(ALL, explicit);
    }

    ScopeBindings inheritNone() {
        return baseContext(ScopeContext.empty());
    }

    ScopeBindings inheritOnly(ScopeLocal<?>... keys) {
        ImmutableSet<ScopeLocal<?>> included = ImmutableSet.copyOf(keys);
        return new ScopeBindings((parent, overrides, owner) -> parent.project(included, overrides, owner), explicit);
    }

    ScopeBindings inheritExcept(ScopeLocal<?>... keys) {
        ImmutableSet<ScopeLocal<?>> excluded = ImmutableSet.copyOf(keys);
        return new ScopeBindings(
                (parent, overrides, owner) ->
                        parent.project(Sets.difference(parent.keys(), excluded), overrides, owner),
                explicit);
    }

    ScopeBindings baseContext(ScopeContext context) {
        checkNotNull(context, "context cannot be null");
        return new ScopeBindings(
                (parent, overrides, owner) ->
                        ActiveBindings.EMPTY.project(ImmutableSet.of(), context.overlay(overrides), owner),
                explicit);
    }

    /**
     * Inherited grants keep their owners. Snapshot imports and explicit bindings use this
     * run's owner, even if the same key already pointed to the very same object.
     */
    ActiveBindings resolveContext(ActiveBindings parent, BindingLifetime owner) {
        return source.resolve(parent, explicit, owner);
    }
}
