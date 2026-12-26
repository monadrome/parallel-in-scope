package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.errorprone.annotations.CheckReturnValue;
import java.util.HashMap;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Immutable bindings of {@link ScopeLocal} keys to application inputs. Keys use identity.
 * Values are shared by reference. Use immutable values or arrange thread-safe access.
 * Keep values alive until the last execution using them exits, even after cancellation.
 *
 * <p>Nested submissions inherit the enclosing task's bindings at admission. Group members and
 * the terminal combine each start from the group bindings. A batch shares one context across
 * its elements and optional combine. On each declaration, {@code where} overlays a key and
 * {@code context} replaces all bindings, including earlier overrides. {@code selectInputs}
 * narrows the inputs declared so far when the parent becomes known. {@code without} removes
 * both the override and the inherited value for a key. These operations leave
 * the caller, siblings, deadlines, cancellation and TransmittableThreadLocal propagation alone.
 *
 * <p>A context carries no task or runtime control state. Keeping one retains its keys and
 * values. Projection limits the bindings carried, but cannot remove references inside a value.
 * Raw keys or unchecked casts can defeat the type guarantees.
 */
@CheckReturnValue
public final class ScopeContext {
    private static final ScopeContext EMPTY = new ScopeContext(ImmutableMap.of());

    private final ImmutableMap<ScopeLocal<?>, Object> values;

    private ScopeContext(ImmutableMap<ScopeLocal<?>, Object> values) {
        this.values = values;
    }

    /** Returns a context with no bindings. Use it to start a child with no inherited inputs. */
    public static ScopeContext empty() {
        return EMPTY;
    }

    /**
     * Returns the bindings active on this thread during task code, or an empty context outside
     * a task. Returning from nested inline execution restores the enclosing task. External
     * futures and arbitrary executor submissions do not acquire a context from this API.
     */
    public static ScopeContext current() {
        TaskExecutionContext task = TaskExecutionContext.current();
        return task == null ? EMPTY : task.scopeContext();
    }

    /**
     * Returns a context with this binding added or replaced, leaving the original unchanged.
     *
     * @throws NullPointerException if the key or value is null
     */
    public <T> ScopeContext with(ScopeLocal<T> key, T value) {
        Map<ScopeLocal<?>, Object> next = new HashMap<>(values);
        next.put(checkNotNull(key, "key cannot be null"), checkNotNull(value, "value cannot be null"));
        return new ScopeContext(ImmutableMap.copyOf(next));
    }

    /**
     * Returns a context without this key. An absent key has no effect.
     *
     * @throws NullPointerException if the key is null
     */
    public ScopeContext without(ScopeLocal<?> key) {
        if (!contains(key)) {
            return this;
        }
        Map<ScopeLocal<?>, Object> next = new HashMap<>(values);
        next.remove(key);
        return next.isEmpty() ? EMPTY : new ScopeContext(ImmutableMap.copyOf(next));
    }

    /**
     * Keeps only the listed bindings from this context. Missing and duplicate keys are ignored.
     * The result does not retain discarded entries through a link to this context.
     *
     * @throws NullPointerException if the array or a key is null
     */
    public ScopeContext select(ScopeLocal<?>... keys) {
        return project(ImmutableSet.copyOf(keys));
    }

    /** Keys available for inheritance at admission. The view shares this snapshot's lifetime. */
    ImmutableSet<ScopeLocal<?>> keys() {
        return values.keySet();
    }

    /** A snapshot and a declaration use the same projection, at different times. */
    ScopeContext project(Set<ScopeLocal<?>> keys) {
        if (keys.isEmpty() || values.isEmpty()) {
            return EMPTY;
        }
        if (keys.containsAll(values.keySet())) {
            return this;
        }
        ImmutableMap.Builder<ScopeLocal<?>, Object> selected = ImmutableMap.builder();
        for (ScopeLocal<?> key : keys) {
            Object value = values.get(key);
            if (value != null) {
                selected.put(key, value);
            }
        }
        ImmutableMap<ScopeLocal<?>, Object> result = selected.buildOrThrow();
        return result.isEmpty() ? EMPTY : new ScopeContext(result);
    }

    /**
     * Reads this key in this context, independently of the calling thread.
     *
     * @throws NullPointerException if the key is null
     * @throws NoSuchElementException if the key is unbound
     */
    public <T> T get(ScopeLocal<T> key) {
        T value = find(key);
        if (value == null) {
            throw key.unbound();
        }
        return value;
    }

    /**
     * Reads from this snapshot alone, returning the fallback if the key is absent.
     * The fallback does not establish a binding, even if the current task has one.
     *
     * @param <T> the value type
     * @param key the identity to look up
     * @param fallback the value to use when the key is absent
     * @return the saved binding or the fallback
     * @throws NullPointerException if the key or fallback is null, even when the key is bound
     */
    public <T> T orElse(ScopeLocal<T> key, T fallback) {
        checkNotNull(fallback, "fallback cannot be null");
        T value = find(key);
        return value != null ? value : fallback;
    }

    /** Returns null only for an absent key. All inserted values are non-null. */
    @SuppressWarnings("unchecked") // Only with(key, value) introduces a new key/value pair.
    private <T> @Nullable T find(ScopeLocal<T> key) {
        return (T) values.get(checkNotNull(key, "key cannot be null"));
    }

    /**
     * Returns whether this context binds the given key.
     *
     * @throws NullPointerException if the key is null
     */
    public boolean contains(ScopeLocal<?> key) {
        return values.containsKey(checkNotNull(key, "key cannot be null"));
    }

    /** Applies explicit declarations to a parent once, sharing an unchanged set of bindings. */
    ScopeContext overlay(ScopeContext overrides) {
        if (overrides.values.isEmpty()) {
            return this;
        }
        if (values.isEmpty()) {
            return overrides;
        }
        Map<ScopeLocal<?>, Object> merged = new HashMap<>(values);
        merged.putAll(overrides.values);
        return new ScopeContext(ImmutableMap.copyOf(merged));
    }
}
