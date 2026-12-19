package io.github.monadrome.parallelinscope.micrometer;

import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.util.Collection;
import java.util.Locale;

/** One counter per valid outcome and reason. Indices are local to this JVM. */
final class OutcomeCounters {
    private static final int SUCCESS = 0;
    private static final int FAILURES = 1;
    private static final int CANCELLATIONS = FAILURES + FailureCause.Kind.values().length;
    private final Counter[] counters = new Counter[CANCELLATIONS + CancellationReason.Kind.values().length];

    static OutcomeCounters tasks(MeterRegistry registry, Tags tags, String role) {
        return new OutcomeCounters(registry, "pis.task.results", tags.and("role", role));
    }

    OutcomeCounters(MeterRegistry registry, String name, Tags tags) {
        counters[SUCCESS] = registry.counter(name, tags.and("outcome", "success", "reason", "none"));
        for (FailureCause.Kind failure : FailureCause.Kind.values()) {
            counters[FAILURES + failure.ordinal()] = registry.counter(
                    name, tags.and("outcome", "failed", "reason", failure.name().toLowerCase(Locale.ROOT)));
        }
        for (CancellationReason.Kind reason : CancellationReason.Kind.values()) {
            counters[CANCELLATIONS + reason.ordinal()] = registry.counter(
                    name,
                    tags.and("outcome", "cancelled", "reason", reason.name().toLowerCase(Locale.ROOT)));
        }
    }

    private static int index(FailureCause failure, CancellationReason cancellation) {
        if (failure != null) {
            return FAILURES + failure.kind().ordinal();
        }
        return cancellation == null
                ? SUCCESS
                : CANCELLATIONS + cancellation.kind().ordinal();
    }

    void record(ScopeTermination scope) {
        counters[index(scope.failureCause(), scope.cancellationReason())].increment();
    }

    void record(ImmediateResult<?> task) {
        counters[index(task.failureCause(), task.cancellationReason())].increment();
    }

    /** Adds one count per input. Pass true only when every supplied task is known to have succeeded. */
    void record(Collection<? extends ImmediateResult<?>> tasks, boolean allSuccessful) {
        if (tasks.isEmpty()) {
            return;
        }
        if (allSuccessful) {
            counters[SUCCESS].increment(tasks.size());
            return;
        }
        int[] counts = new int[counters.length];
        for (ImmediateResult<?> task : tasks) {
            counts[index(task.failureCause(), task.cancellationReason())]++;
        }
        for (int i = 0; i < counts.length; i++) {
            if (counts[i] > 0) {
                counters[i].increment(counts[i]);
            }
        }
    }
}
