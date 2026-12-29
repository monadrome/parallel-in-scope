package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Read-only snapshot of one group run's successful member values, published by {@link
 * TaskGroupResult#valuesOrThrow()} and handed to a terminal {@link Combiner}.
 *
 * <p>Typed lookup uses the exact {@link TaskKey} supplied at declaration. Dynamic lookup by
 * zero-based declaration position ({@link #valueAt(int)}) or name ({@link #valueOf(String)})
 * returns {@code Object}. The order is the order members were declared ({@code par} and {@code
 * adopt} calls), never the order tasks completed in. Successful null values are allowed.
 *
 * <p>The snapshot is shallowly immutable and never blocks: it contains only completed members'
 * successful values. User objects inside it are not copied or frozen.
 *
 * <p>Types are enforced by the compiler; no runtime type information is stored or checked. Raw
 * types and unchecked casts can defeat this guarantee and are the caller's responsibility.
 */
public final class GroupValues {
    // Small groups avoid building and retaining a table for a handful of reads.
    private static final int INDEX_THRESHOLD = 32;

    private final ImmutableList<String> names;
    private final ImmutableMap<String, Integer> positions;

    private final ImmutableList<TaskKey<?>> keys;

    private final List<@Nullable Object> values;

    private GroupValues(ImmutableList<String> names, ImmutableList<TaskKey<?>> keys, List<@Nullable Object> values) {
        this.names = names;
        this.positions = indexNames(names);

        this.keys = keys;
        this.values = Collections.unmodifiableList(new ArrayList<>(values));
    }

    private static ImmutableMap<String, Integer> indexNames(ImmutableList<String> names) {
        if (names.size() < INDEX_THRESHOLD) {
            return ImmutableMap.of();
        }
        ImmutableMap.Builder<String, Integer> index = ImmutableMap.builderWithExpectedSize(names.size());
        for (int i = 0; i < names.size(); i++) {
            index.put(names.get(i), i);
        }
        return index.buildOrThrow();
    }

    /** Builds a snapshot from declaration-ordered member keys and settled values. */
    static GroupValues of(ImmutableList<String> names, ImmutableList<TaskKey<?>> keys, List<@Nullable Object> values) {
        return new GroupValues(names, keys, values);
    }

    /**
     * The number of plain members; the terminal combine never occupies a slot.
     *
     * @return the number of positions available through {@link #valueAt(int)}
     */
    public int size() {
        return names.size();
    }

    /**
     * The value at a declaration position, or null when the member succeeded with null.
     *
     * @param index the zero-based member index in declaration order
     * @return the successful value at that position, possibly null
     * @throws IndexOutOfBoundsException if {@code index} is negative or not less than {@link #size()}
     */
    public @Nullable Object valueAt(int index) {
        checkIndex(index);
        return values.get(index);
    }

    /**
     * The value of the named member, or null when the member succeeded with null.
     *
     * @param name the declared member name
     * @return the successful value for that name, possibly null
     * @throws NullPointerException if {@code name} is null
     * @throws IllegalArgumentException if no member was declared with that name
     */
    public @Nullable Object valueOf(String name) {
        return values.get(locate(name));
    }

    /**
     * Reads a member using the exact key object supplied at declaration. A successful null is
     * returned as null; an absent key throws even when another member has the same name and type.
     * The terminal combine is not a member of this view.
     *
     * @param <T> the value type declared by the member key
     * @param key the original member key, matched by identity
     * @return the typed value, possibly null on success
     * @throws NullPointerException if the key is null
     * @throws IllegalArgumentException if the key was not declared as a member of this group
     */
    public <T> @Nullable T valueOf(TaskKey<T> key) {
        checkNotNull(key, "key cannot be null");
        int index = positions.isEmpty() ? keys.indexOf(key) : positions.getOrDefault(key.name(), -1);
        checkArgument(index >= 0 && keys.get(index) == key, "no member declared with task key '%s'", key);
        return cast(values.get(index));
    }

    private void checkIndex(int index) {
        if (index < 0 || index >= values.size()) {
            throw new IndexOutOfBoundsException(
                    "index " + index + " is out of bounds for a group with " + values.size() + " members");
        }
    }

    private int locate(String name) {
        checkNotNull(name, "name cannot be null");
        int index = positions.isEmpty() ? names.indexOf(name) : positions.getOrDefault(name, -1);
        if (index < 0) {
            throw new IllegalArgumentException("no member named '" + name + "'");
        }
        return index;
    }

    @SuppressWarnings({"unchecked", "TypeParameterUnusedInFormals"})
    private static <T> @Nullable T cast(@Nullable Object value) {
        return (T) value;
    }

    /**
     * Returns a diagnostic string with the member count only; member names and values stay
     * readable through the accessors, and printing them could expose configured labels or be
     * arbitrarily large. The format is for logs and debuggers, not for parsing.
     */
    @Override
    public String toString() {
        return "GroupValues[size=" + names.size() + ']';
    }
}
