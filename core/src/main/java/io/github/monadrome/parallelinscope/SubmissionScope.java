package io.github.monadrome.parallelinscope;

import org.jspecify.annotations.Nullable;

/**
 * Thread-local submission state used only while submitting work to an executor.
 *
 * <p>A submission has a multi-task unit configuration but no current task. This scope lets a {@code
 * SubmissionAwareBlockingQueue} apply the unit's enqueue policy before a worker begins executing a task.
 *
 * <p>Callers bracket one handoff attempt: install the unit, hand the task off (a task already
 * settled is not handed off), and restore the returned previous unit in {@code finally}. Restoration is stack-wise, so a nested
 * submission made by inline execution after a rejection restores the outer unit.
 */
final class SubmissionScope {
    private static final ThreadLocal<@Nullable MultiTaskContext> CURRENT = new ThreadLocal<>();

    private SubmissionScope() {}

    /** Returns the unit currently being submitted, or null outside a submission. */
    static @Nullable MultiTaskContext current() {
        return CURRENT.get();
    }

    /** Installs a unit for one submission and returns the unit it replaced. */
    static @Nullable MultiTaskContext install(MultiTaskContext context) {
        MultiTaskContext previous = CURRENT.get();
        CURRENT.set(context);
        return previous;
    }

    /** Restores the unit returned from {@link #install(MultiTaskContext)}. */
    static void restore(@Nullable MultiTaskContext context) {
        if (context == null) CURRENT.remove();
        else CURRENT.set(context);
    }
}
