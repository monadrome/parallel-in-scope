package io.github.monadrome.parallelinscope;

/**
 * Access to the bindings granted by one run. An inherited key can retain this flag without
 * retaining the parent, its other inputs or any execution controls.
 */
final class BindingLifetime {
    /** Unrestricted grants need neither a per-run allocation nor an entry in the owner map. */
    static final BindingLifetime DEFAULT = new BindingLifetime();

    private volatile boolean closed;

    /** A dynamic read linearizes at this load. A previously returned reference remains usable. */
    boolean closed() {
        return closed;
    }

    /** Publish closure once cleanup ends, independently of cancellation and physical task exit. */
    void close() {
        if (this != DEFAULT) {
            closed = true;
        }
    }
}
