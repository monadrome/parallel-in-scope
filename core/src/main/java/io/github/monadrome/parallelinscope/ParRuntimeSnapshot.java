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

    private final boolean closed;
    private final int activeAdmissions;
    private final int undrainedBatches;
    private final int unexitedExecutionSignals;

    ParRuntimeSnapshot(boolean closed, int activeAdmissions, int undrainedBatches, int unexitedExecutionSignals) {
        this.closed = closed;
        this.activeAdmissions = activeAdmissions;
        this.undrainedBatches = undrainedBatches;
        this.unexitedExecutionSignals = unexitedExecutionSignals;
    }

    /**
     * Whether shutdown has begun; new submissions are rejected once true.
     *
     * @return {@code true} if shutdown had begun when sampled
     */
    public boolean closed() {
        return closed;
    }

    /**
     * Admissions currently setting up work, including the initial executor handoffs.
     * A handoff can run a task inline. Subsequent waits for results and cleanup
     * never extend this count.
     *
     * @return the number of admissions still setting up or handing off work
     */
    public int activeAdmissions() {
        return activeAdmissions;
    }

    /**
     * Admitted runs whose futures have not all reached a terminal state yet.
     *
     * @return the number of runs with at least one unsettled future
     */
    public int undrainedBatches() {
        return undrainedBatches;
    }

    /**
     * Admitted runs with at least one direct task execution whose exit has not been confirmed. The unit
     * is a run, not an execution: each admitted batch, group, or single task contributes one count until
     * every direct execution has exited or has been prevented from starting. A batch with a hundred
     * outstanding executions therefore contributes 1. A cancelled task completes its future immediately
     * but may still be running user code, so this can exceed zero while {@link #undrainedBatches()}
     * is already zero — the distinction {@link ParRuntime#awaitQuiescence(java.time.Duration)}
     * waits on.
     *
     * @return the number of runs awaiting direct execution exit, counted once per run
     */
    public int unexitedExecutionSignals() {
        return unexitedExecutionSignals;
    }

    @Override
    public String toString() {
        return "ParRuntimeSnapshot{closed=" + closed
                + ", activeAdmissions=" + activeAdmissions
                + ", undrainedBatches=" + undrainedBatches
                + ", unexitedExecutionSignals=" + unexitedExecutionSignals
                + '}';
    }
}
