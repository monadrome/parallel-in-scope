package integrations.metrics;

import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.slf4j.LoggerFactory;

/**
 * Thread-safe, synchronous recorder for one application operation. Bind once at startup.
 * Factories register counters in the caller's registry and propagate configuration errors.
 * Use distinct enum names (lowercased with Locale.ROOT) for distinct operations of the same kind.
 * The caller owns the registry and must keep it open while recording.
 *
 * @param <R> the frozen result shape
 */
public final class ResultMetrics<R> {
    private final Consumer<R> record;
    private final AtomicBoolean warned = new AtomicBoolean();

    private ResultMetrics(Consumer<R> record) {
        this.record = record;
    }

    private static Tags tags(Enum<?> operation, String kind) {
        return Tags.of("operation", operation.name().toLowerCase(Locale.ROOT), "kind", kind);
    }

    /** Counts a map and its input positions, including positions never submitted. */
    public static ResultMetrics<TaskBatchResult<?>> batch(MeterRegistry registry, Enum<?> operation) {
        ResultMeters meters = new ResultMeters(registry, tags(operation, "batch"), "element");
        return new ResultMetrics<>(result -> {
            meters.scope(result.termination(), result.unexitedExecutions());
            meters.tasks(result.results(), result.termination().successful());
        });
    }

    /** Counts a combined batch as one scope, its elements and one separate combine. */
    public static ResultMetrics<BatchCombinedResult<?, ?>> combinedBatch(MeterRegistry registry, Enum<?> operation) {
        Tags tags = tags(operation, "combined_batch");
        ResultMeters meters = new ResultMeters(registry, tags, "element");
        OutcomeCounters combine = OutcomeCounters.tasks(registry, tags, "combine");
        return new ResultMetrics<>(result -> {
            meters.scope(result.termination(), result.unexitedExecutions());
            TaskBatchResult<?> batch = result.batchResult();
            meters.tasks(batch.results(), batch.termination().successful());
            combine.record(result.terminalResult());
        });
    }

    /** Counts each member and the optional combine, including a skipped combine. */
    public static ResultMetrics<TaskGroupResult<?>> group(MeterRegistry registry, Enum<?> operation) {
        Tags tags = tags(operation, "group");
        ResultMeters meters = new ResultMeters(registry, tags, "member");
        OutcomeCounters combine = OutcomeCounters.tasks(registry, tags, "combine");
        return new ResultMetrics<>(result -> {
            meters.scope(result.termination(), result.unexitedExecutions());
            meters.tasks(result.results().values(), result.termination().successful());
            if (result.terminalResult() != null) {
                combine.record(result.terminalResult());
            }
        });
    }

    /** Counts the race decision independently of all candidate outcomes, including non-winners. */
    public static ResultMetrics<BatchRaceResult<?>> race(MeterRegistry registry, Enum<?> operation) {
        ResultMeters meters = new ResultMeters(registry, tags(operation, "race"), "candidate");
        return new ResultMetrics<>(result -> {
            meters.scope(result.termination(), result.unexitedExecutions());
            meters.tasks(result.results(), false);
        });
    }

    /**
     * Adds one sample per call, including repeated calls with the same result. Call before
     * reading values that may throw. A recording RuntimeException can leave partial counts.
     * Reports the first such failure per recorder without retrying. Errors propagate.
     *
     * @param result non-null frozen result
     */
    public void record(R result) {
        Objects.requireNonNull(result, "result");
        try {
            record.accept(result);
        } catch (RuntimeException failure) {
            if (warned.compareAndSet(false, true)) {
                try {
                    LoggerFactory.getLogger(ResultMetrics.class).warn("Result metrics may be incomplete", failure);
                } catch (RuntimeException ignored) {
                    // A broken logging provider must also leave the business outcome intact.
                }
            }
        }
    }
}
