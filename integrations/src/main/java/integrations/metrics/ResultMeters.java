package integrations.metrics;

import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.util.Collection;
import java.util.Map;

/** Shared handles for one scope shape and its non-combine tasks. */
final class ResultMeters {
    private final OutcomeCounters confirmed;
    private final OutcomeCounters unconfirmed;
    private final Counter missingExits;
    private final OutcomeCounters tasks;

    ResultMeters(MeterRegistry registry, Tags tags, String role) {
        confirmed = new OutcomeCounters(registry, "pis.scope.results", tags.and("exit", "confirmed"));
        unconfirmed = new OutcomeCounters(registry, "pis.scope.results", tags.and("exit", "unconfirmed"));
        missingExits = registry.counter("pis.execution.exit.unconfirmed", tags);
        tasks = OutcomeCounters.tasks(registry, tags, role);
    }

    void scope(ScopeTermination termination, Map<String, Integer> unexited) {
        if (unexited.isEmpty()) {
            confirmed.record(termination);
        } else {
            unconfirmed.record(termination);
            long count = 0;
            for (int slots : unexited.values()) {
                count += slots;
            }
            missingExits.increment(count);
        }
    }

    void tasks(Collection<? extends ImmediateResult<?>> results, boolean allSuccessful) {
        tasks.record(results, allSuccessful);
    }
}
