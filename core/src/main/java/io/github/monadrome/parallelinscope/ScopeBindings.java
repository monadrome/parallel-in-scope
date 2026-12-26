package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Sets;
import java.util.Set;

/**
 * A declaration keeps the keys to read from the future parent and the values already known.
 * It never captures the caller or chains back through discarded overrides.
 */
final class ScopeBindings {
    static final ScopeBindings INHERIT = new ScopeBindings(true, ImmutableSet.of(), ScopeContext.empty());

    /** Before selection the keys are exclusions. After selection only the listed keys can be inherited. */
    private final boolean inheritByDefault;

    private final ImmutableSet<ScopeLocal<?>> keys;
    private final ScopeContext explicit;

    private ScopeBindings(boolean inheritByDefault, ImmutableSet<ScopeLocal<?>> keys, ScopeContext explicit) {
        this.inheritByDefault = inheritByDefault;
        this.keys = keys;
        this.explicit = explicit;
    }

    /**
     * Replace all inherited and explicit inputs with the supplied snapshot.
     *
     * @throws NullPointerException if the context is null
     */
    static ScopeBindings replace(ScopeContext context) {
        return new ScopeBindings(false, ImmutableSet.of(), checkNotNull(context, "context cannot be null"));
    }

    /**
     * Override the current value of one key, including a key excluded by a previous selection.
     *
     * @throws NullPointerException if the key or value is null
     */
    <T> ScopeBindings where(ScopeLocal<T> key, T value) {
        return new ScopeBindings(inheritByDefault, keys, explicit.with(key, value));
    }

    /**
     * Remove any override and prevent the parent's binding from becoming visible in its place.
     *
     * @throws NullPointerException if the key is null
     */
    ScopeBindings without(ScopeLocal<?> key) {
        ScopeContext remaining = explicit.without(key);
        ImmutableSet<ScopeLocal<?>> removed = ImmutableSet.of(key);
        ImmutableSet<ScopeLocal<?>> next =
                ImmutableSet.copyOf(inheritByDefault ? Sets.union(keys, removed) : Sets.difference(keys, removed));
        return new ScopeBindings(inheritByDefault, next, remaining);
    }

    /**
     * Copy the keys immediately and project both halves of the declaration. A later selection
     * can keep a new explicit binding but cannot restore an excluded parent binding.
     *
     * @throws NullPointerException if the key array or any key is null
     */
    ScopeBindings selectInputs(ScopeLocal<?>... keys) {
        ImmutableSet<ScopeLocal<?>> selected = ImmutableSet.copyOf(keys);
        return new ScopeBindings(false, ImmutableSet.copyOf(inheritedFrom(selected)), explicit.project(selected));
    }

    /** Apply the same inheritance rule to a new selection or the actual parent keys. */
    private Set<ScopeLocal<?>> inheritedFrom(Set<ScopeLocal<?>> available) {
        if (keys.isEmpty()) {
            return inheritByDefault ? available : keys;
        }
        return inheritByDefault ? Sets.difference(available, keys) : Sets.intersection(keys, available);
    }

    /** Resolve against the enclosing task, or against the group for a member or combine. */
    ScopeContext resolve(ScopeContext parent) {
        if (keys.isEmpty()) {
            return inheritByDefault ? parent.overlay(explicit) : explicit;
        }
        return parent.project(inheritedFrom(parent.keys()), explicit);
    }
}
