package io.github.monadrome.parallelinscope;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Sets;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * A resolved task environment. The sparse owner map guards only revocable values.
 * Inheritance projects both maps together, including expired grants, so a late child cannot
 * silently turn a revoked key into an optional missing input.
 */
final class ResolvedBindings {
    static final ResolvedBindings EMPTY = new ResolvedBindings(ScopeContext.empty(), ImmutableMap.of());

    private final ScopeContext values;
    private final ImmutableMap<ScopeLocal<?>, BindingLifetime> owners;

    private ResolvedBindings(ScopeContext values, ImmutableMap<ScopeLocal<?>, BindingLifetime> owners) {
        this.values = values;
        this.owners = owners;
    }

    static ResolvedBindings of(ScopeContext values) {
        return values == ScopeContext.empty() ? EMPTY : new ResolvedBindings(values, ImmutableMap.of());
    }

    /** Internal admission must inherit the grants themselves, never a public snapshot. */
    static ResolvedBindings current() {
        TaskExecutionContext task = TaskExecutionContext.current();
        return task == null ? EMPTY : task.resolvedBindings();
    }

    <T> @Nullable T find(ScopeLocal<T> key) {
        BindingLifetime owner = owners.get(key);
        if (owner != null && owner.closed()) {
            throw key.revoked();
        }
        return values.find(key);
    }

    /**
     * Closure is monotonic. At the start of the first scan that adds no expired keys,
     * every excluded key was already closed and each included one was still open.
     * Each retry removes at least one key, so closure cannot starve a capture.
     */
    ScopeContext snapshot() {
        if (owners.isEmpty()) {
            return values;
        }
        Set<ScopeLocal<?>> expired = new HashSet<>();
        int previous;
        do {
            previous = expired.size();
            for (Map.Entry<ScopeLocal<?>, BindingLifetime> entry : owners.entrySet()) {
                if (entry.getValue().closed()) {
                    expired.add(entry.getKey());
                }
            }
        } while (expired.size() != previous);
        return expired.isEmpty() ? values : values.project(Sets.difference(values.keys(), expired));
    }

    Set<ScopeLocal<?>> keys() {
        return values.keys();
    }

    /** The override's origin wins even if it binds exactly the same object as the parent. */
    ResolvedBindings project(Set<ScopeLocal<?>> inherited, ScopeContext explicit, BindingLifetime owner) {
        ScopeContext result = values.project(inherited, explicit);
        if (result == values && explicit.keys().isEmpty()) {
            return this;
        }
        if (owners.isEmpty() && owner == BindingLifetime.DEFAULT) {
            return of(result);
        }
        ImmutableMap.Builder<ScopeLocal<?>, BindingLifetime> retained = ImmutableMap.builder();
        for (Map.Entry<ScopeLocal<?>, BindingLifetime> entry : owners.entrySet()) {
            if (inherited.contains(entry.getKey()) && !explicit.contains(entry.getKey())) {
                retained.put(entry);
            }
        }
        if (owner != BindingLifetime.DEFAULT) {
            for (ScopeLocal<?> key : explicit.keys()) {
                retained.put(key, owner);
            }
        }
        return new ResolvedBindings(result, retained.buildOrThrow());
    }
}
