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
final class ActiveBindings {
    static final ActiveBindings EMPTY = new ActiveBindings(ScopeContext.empty(), ImmutableMap.of());

    private final ScopeContext values;
    private final ImmutableMap<ScopeLocal<?>, BindingLifetime> owners;

    private ActiveBindings(ScopeContext values, ImmutableMap<ScopeLocal<?>, BindingLifetime> owners) {
        this.values = values;
        this.owners = owners;
    }

    static ActiveBindings of(ScopeContext values) {
        return values == ScopeContext.empty() ? EMPTY : new ActiveBindings(values, ImmutableMap.of());
    }

    /** Internal admission must inherit the grants themselves, never a public snapshot. */
    static ActiveBindings current() {
        TaskExecutionContext task = TaskExecutionContext.current();
        return task == null ? EMPTY : task.activeBindings();
    }

    <T> @Nullable T find(ScopeLocal<T> key) {
        BindingLifetime owner = owners.get(key);
        if (owner != null && owner.closed()) {
            throw key.revoked();
        }
        return values.find(key);
    }

    /**
     * Exports only readable values. Each owner can close once. If one closed during the
     * scan, repeat until every included grant was open at the end of the first pass.
     * This gives one instant for the whole snapshot, even across several ancestors.
     */
    ScopeContext snapshot() {
        if (owners.isEmpty()) {
            return values;
        }
        Set<ScopeLocal<?>> expired = new HashSet<>();
        do {
            for (Map.Entry<ScopeLocal<?>, BindingLifetime> entry : owners.entrySet()) {
                if (entry.getValue().closed()) {
                    expired.add(entry.getKey());
                }
            }
        } while (anotherClosed(expired));
        return expired.isEmpty() ? values : values.project(Sets.difference(values.keys(), expired));
    }

    private boolean anotherClosed(Set<ScopeLocal<?>> expired) {
        for (Map.Entry<ScopeLocal<?>, BindingLifetime> entry : owners.entrySet()) {
            if (!expired.contains(entry.getKey()) && entry.getValue().closed()) {
                return true;
            }
        }
        return false;
    }

    Set<ScopeLocal<?>> keys() {
        return values.keys();
    }

    /** The override's origin wins even if it binds exactly the same object as the parent. */
    ActiveBindings project(Set<ScopeLocal<?>> inherited, ScopeContext explicit, BindingLifetime owner) {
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
        return new ActiveBindings(result, retained.buildOrThrow());
    }
}
