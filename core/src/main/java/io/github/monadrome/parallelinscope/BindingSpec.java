package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Sets;

/**
 * An immutable choice of base and a separate overlay. Changing the source drops the previous
 * source and keeps every explicit binding. No declaration captures a caller or a live owner.
 */
final class BindingSpec {
    private interface Source {
        ResolvedBindings resolve(ResolvedBindings parent, ScopeContext explicit, BindingLifetime owner);
    }

    private static final Source ALL = (parent, explicit, owner) -> parent.project(parent.keys(), explicit, owner);
    private static final Source NONE =
            (parent, explicit, owner) -> ResolvedBindings.EMPTY.project(ImmutableSet.of(), explicit, owner);
    static final BindingSpec INHERIT = new BindingSpec(ALL, ScopeContext.empty());

    private final Source source;
    // Explicit keys can never become unbound, so their snapshot values are permanently shadowed.
    private final ScopeContext snapshot;
    private final ScopeContext explicit;

    private BindingSpec(Source source, ScopeContext explicit) {
        this(source, ScopeContext.empty(), explicit);
    }

    private BindingSpec(Source source, ScopeContext snapshot, ScopeContext explicit) {
        this.source = source;
        this.snapshot = snapshot;
        this.explicit = explicit;
    }

    <T> BindingSpec binding(ScopeLocal<T> key, T value) {
        return new BindingSpec(source, snapshot.without(key), explicit.with(key, value));
    }

    BindingSpec inheritAll() {
        return new BindingSpec(ALL, explicit);
    }

    BindingSpec inheritNone() {
        return new BindingSpec(NONE, explicit);
    }

    BindingSpec inheritOnly(ScopeLocal<?>... keys) {
        ImmutableSet<ScopeLocal<?>> included = ImmutableSet.copyOf(keys);
        return new BindingSpec((parent, overrides, owner) -> parent.project(included, overrides, owner), explicit);
    }

    BindingSpec inheritExcept(ScopeLocal<?>... keys) {
        ImmutableSet<ScopeLocal<?>> excluded = ImmutableSet.copyOf(keys);
        return new BindingSpec(
                (parent, overrides, owner) ->
                        parent.project(Sets.difference(parent.keys(), excluded), overrides, owner),
                explicit);
    }

    BindingSpec baseContext(ScopeContext context) {
        checkNotNull(context, "context cannot be null");
        ScopeContext snapshot =
                explicit.keys().isEmpty() ? context : context.project(Sets.difference(context.keys(), explicit.keys()));
        return new BindingSpec(NONE, snapshot, explicit);
    }

    /**
     * Inherited grants keep their owners. Snapshot imports and explicit bindings use this
     * run's owner, even if the same key already pointed to the very same object.
     */
    ResolvedBindings resolveContext(ResolvedBindings parent, BindingLifetime owner) {
        return source.resolve(parent, snapshot.overlay(explicit), owner);
    }
}
