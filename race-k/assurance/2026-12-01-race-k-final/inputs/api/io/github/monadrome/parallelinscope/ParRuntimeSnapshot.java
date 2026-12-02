package io.github.monadrome.parallelinscope;

import com.google.errorprone.annotations.Immutable;

/**
 * A diagnostic sample of a {@link ParRuntime}'s shutdown/drain state, produced by {@link
 * ParRuntime#snapshot()}.
 *
 * <p>Each field is an independent read of a concurrent counter, so the snapshot is not
 * linearizable: it explains a stuck {@link ParRuntime#awaitQuiescence(java.time.Duration)} to an
 * operator, and must not drive control flow or substitute for the quiescence wait itself.
 */
@Immutable
public final class ParRuntimeSnapshot {

    /**
     * Whether shutdown has begun; new submissions are rejected once true.
     */
    public boolean closed() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Admissions currently setting up a batch or group on their calling threads.
     */
    public int activeAdmissions() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Admitted runs whose futures have not all reached a terminal state yet.
     */
    public int undrainedBatches() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Admitted runs with at least one direct task execution whose exit has not been confirmed. The unit
     * is a run, not an execution: each admitted batch, group, or single task contributes one count until
     * every direct execution has exited or has been prevented from starting. A batch with a hundred
     * outstanding executions therefore contributes 1. A cancelled task completes its future immediately
     * but may still be running user code, so this can exceed zero while {@link #undrainedBatches()}
     * is already zero — the distinction {@link ParRuntime#awaitQuiescence(java.time.Duration)}
     * waits on.
     */
    public int unexitedExecutionSignals() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    @Override
    public String toString() {
        throw new UnsupportedOperationException("sanitized API view");
    }
}
