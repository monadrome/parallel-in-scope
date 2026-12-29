package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.errorprone.annotations.CheckReturnValue;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Immutable bindings of {@link ScopeLocal} keys to application inputs. Keys use identity.
 * Values are shared by reference. Use immutable values or arrange thread-safe access.
 * Keep values alive until the last execution using them exits, even after cancellation.
 *
 * <p>Capture with {@link #capture()} and supply the result with {@link ScopeStart#baseContext}.
 * Inheriting from a parent preserves its access limits. Capturing instead obtains the values
 * while they are accessible. A later close cannot revoke a saved value.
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

    /**
     * Returns a context with no bindings. Use it to start a child with no inherited inputs.
     *
     * @return a snapshot containing no keys
     */
    public static ScopeContext empty() {
        return EMPTY;
    }

    /**
     * Captures the bindings readable at one instant during this call. The snapshot omits revoked
     * bindings and is empty outside a task. Later revocation leaves the snapshot readable.
     * Values are shared by reference.
     *
     * <p>Nested inline execution restores the enclosing task. External futures and arbitrary
     * executor submissions do not acquire a context from this API.
     *
     * @return a shallow snapshot of the current readable bindings, empty outside a task
     */
    public static ScopeContext capture() {
        return ResolvedBindings.current().snapshot();
    }

    /**
     * Returns a context with this binding added or replaced, leaving the original unchanged.
     *
     * @param <T> the value type associated with the key
     * @param key the key to add or replace
     * @param value the non-null object to share by reference
     * @return a snapshot with the new binding and all other keys preserved
     * @throws NullPointerException if the key or value is null
     */
    @SuppressWarnings("ReferenceEquality") // Only identity preserves the binding without invoking application code.
    public <T> ScopeContext with(ScopeLocal<T> key, T value) {
        checkNotNull(key, "key cannot be null");
        checkNotNull(value, "value cannot be null");
        if (values.get(key) == value) {
            return this;
        }
        if (values.isEmpty()) {
            return new ScopeContext(ImmutableMap.of(key, value));
        }
        return new ScopeContext(copyExcept(key).put(key, value).buildOrThrow());
    }

    /**
     * Returns a context without this key. An absent key has no effect.
     *
     * @param key the key to remove
     * @return a snapshot retaining all other bindings
     * @throws NullPointerException if the key is null
     */
    public ScopeContext without(ScopeLocal<?> key) {
        if (!contains(key)) {
            return this;
        }
        return values.size() == 1 ? EMPTY : new ScopeContext(copyExcept(key).buildOrThrow());
    }

    /** Omit the old entry before adding a replacement so the builder never holds both values. */
    private ImmutableMap.Builder<ScopeLocal<?>, Object> copyExcept(ScopeLocal<?> key) {
        ImmutableMap.Builder<ScopeLocal<?>, Object> next = ImmutableMap.builderWithExpectedSize(values.size());
        for (Map.Entry<ScopeLocal<?>, Object> entry : values.entrySet()) {
            if (entry.getKey() != key) {
                next.put(entry);
            }
        }
        return next;
    }

    /**
     * Keeps only the listed bindings from this context. Missing and duplicate keys are ignored.
     * The result does not retain discarded entries through a link to this context.
     *
     * @param keys the keys to keep, matched by identity
     * @return a snapshot containing only the selected bindings that were present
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
        return project(keys, EMPTY);
    }

    /** Applies explicit declarations to a parent once, sharing an unchanged set of bindings. */
    ScopeContext overlay(ScopeContext overrides) {
        return overrides.values.isEmpty() ? this : project(keys(), overrides);
    }

    /** Copy only surviving parent entries and add the explicit values in the same map. */
    ScopeContext project(Set<ScopeLocal<?>> keys, ScopeContext overrides) {
        if (values.isEmpty() || keys.isEmpty()) {
            return overrides;
        }
        if (overrides.values.isEmpty() && keys.containsAll(values.keySet())) {
            return this;
        }
        ImmutableMap.Builder<ScopeLocal<?>, Object> selected = ImmutableMap.builder();
        for (ScopeLocal<?> key : keys) {
            Object value = values.get(key);
            if (value != null && !overrides.values.containsKey(key)) {
                selected.put(key, value);
            }
        }
        ImmutableMap<ScopeLocal<?>, Object> result =
                selected.putAll(overrides.values).buildOrThrow();
        return result.isEmpty() ? EMPTY : new ScopeContext(result);
    }

    /**
     * Reads this key in this context, independently of the calling thread.
     *
     * @param <T> the value type associated with the key
     * @param key the key to look up in this snapshot
     * @return the non-null value stored for this exact key
     * @throws NullPointerException if the key is null
     * @throws NoSuchElementException if the key is unbound
     */
    public <T> T get(ScopeLocal<T> key) {
        return key.requireValue(find(key));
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
    <T> @Nullable T find(ScopeLocal<T> key) {
        return (T) values.get(checkNotNull(key, "key cannot be null"));
    }

    /**
     * Returns whether this context binds the given key.
     *
     * @param key the key to test in this snapshot
     * @return {@code true} if this snapshot contains a binding for this exact key
     * @throws NullPointerException if the key is null
     */
    public boolean contains(ScopeLocal<?> key) {
        return values.containsKey(checkNotNull(key, "key cannot be null"));
    }
}
