package io.github.monadrome.parallelinscope.micrometer;

import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.util.Map;

/** Shared handles for one scope shape and its non-combine tasks. */
final class ResultMeters {
    private final OutcomeCounters confirmed;
    private final OutcomeCounters unconfirmed;
    private final Counter unconfirmedExits;
    private final OutcomeCounters tasks;

    ResultMeters(MeterRegistry registry, Tags tags, String role) {
        confirmed = new OutcomeCounters(registry, "pis.scope.results", tags.and("exit", "confirmed"));
        unconfirmed = new OutcomeCounters(registry, "pis.scope.results", tags.and("exit", "unconfirmed"));
        unconfirmedExits = registry.counter("pis.execution.exit.unconfirmed", tags);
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
            unconfirmedExits.increment(count);
        }
    }

    void tasks(TaskBatchResult<?> batch) {
        tasks.record(batch.results(), batch.termination().successful());
    }

    void tasks(TaskGroupResult<?> group) {
        tasks.record(group.results().values(), group.termination().successful());
    }

    void tasks(BatchRaceResult<?> race) {
        // A winning race can still have failed and cancelled candidates.
        tasks.record(race.results(), false);
    }
}
