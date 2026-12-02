package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import com.google.common.collect.ImmutableList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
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

    /**
     * The number of plain members; the terminal combine never occupies a slot.
     */
    public int size() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * The value at a declaration position, or null when the member succeeded with null.
     *
     * @throws IndexOutOfBoundsException if {@code index} is negative or not less than {@link #size()}
     */
    @Nullable
    public Object valueAt(int index) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * The value of the named member, or null when the member succeeded with null.
     *
     * @throws NullPointerException if {@code name} is null
     * @throws IllegalArgumentException if no member was declared with that name
     */
    @Nullable
    public Object valueOf(String name) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Reads a member using the exact key object supplied at declaration. A successful null is
     * returned as null; an absent key throws even when another member has the same name and type.
     * The terminal combine is not a member of this view.
     *
     * @throws NullPointerException if the key is null
     * @throws IllegalArgumentException if the key was not declared as a member of this group
     */
    @Nullable
    public <T> T valueOf(TaskKey<T> key) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns a diagnostic string with the member count only; member names and values stay
     * readable through the accessors, and printing them could expose configured labels or be
     * arbitrarily large. The format is for logs and debuggers, not for parsing.
     */
    @Override
    public String toString() {
        throw new UnsupportedOperationException("sanitized API view");
    }
}
