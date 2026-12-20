package io.github.monadrome.parallelinscope.micrometer;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.collect.Maps;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ParRuntimeStats;
import io.github.monadrome.parallelinscope.ParRuntimeStats.Counts;
import io.github.monadrome.parallelinscope.ParRuntimeStats.Kind;
import io.github.monadrome.parallelinscope.ParRuntimeStats.Outcomes;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Exposes a statistics-enabled runtime through application-owned registries. Bind once at startup.
 * Keep the runtime alive for the lifetime of its meters. Reserve the {@code pis.} namespace and
 * preserve the tag keys and values when configuring filters.
 */
public final class ParRuntimeMetrics implements MeterBinder {
    // Only simultaneous bind calls need reservations. Registered meters identify completed bindings.
    private static final Set<Map.Entry<MeterRegistry, String>> BINDING = ConcurrentHashMap.newKeySet();
    private final ParRuntime runtime;
    private final String name;

    /** Uses the runtime tag {@code default} for a single runtime. */
    public ParRuntimeMetrics(ParRuntime runtime) {
        this(runtime, "default");
    }

    /** Uses a stable runtime name unique within each registry. */
    public ParRuntimeMetrics(ParRuntime runtime, String name) {
        this.runtime = checkNotNull(runtime, "runtime cannot be null");
        checkArgument(
                !checkNotNull(name, "runtime name cannot be null").trim().isEmpty(), "runtime name cannot be blank");
        this.name = name;
    }

    /**
     * Binds cumulative counts, including calls made before binding, and live diagnostic gauges.
     * Registration failures propagate and may leave some meters registered.
     *
     * @throws IllegalStateException if statistics are disabled or this runtime name is already in use
     */
    @Override
    public void bindTo(MeterRegistry registry) {
        ParRuntimeStats stats = runtime.stats();
        Map.Entry<MeterRegistry, String> key =
                Maps.immutableEntry(checkNotNull(registry, "registry cannot be null"), name);
        if (!BINDING.add(key)) {
            throw duplicate();
        }
        try {
            if (registry.getMeters().stream()
                    .anyMatch(meter -> meter.getId().getName().startsWith("pis.")
                            && name.equals(meter.getId().getTag("runtime")))) {
                throw duplicate();
            }
            Tags tags = Tags.of("runtime", name);
            Gauge.builder(
                            "pis.runtime.admissions.active",
                            runtime,
                            r -> r.snapshot().activeAdmissions())
                    .tags(tags)
                    .register(registry);
            Gauge.builder(
                            "pis.runtime.runs.undrained",
                            runtime,
                            r -> r.snapshot().undrainedBatches())
                    .tags(tags)
                    .register(registry);
            Gauge.builder(
                            "pis.runtime.runs.exit.unconfirmed",
                            runtime,
                            r -> r.snapshot().unexitedExecutionSignals())
                    .tags(tags)
                    .register(registry);
            for (String operation : stats.operations()) {
                for (Kind kind : Kind.values()) {
                    bind(
                            registry,
                            tags.and("operation", operation, "kind", label(kind)),
                            kind,
                            stats.scope(operation, kind));
                }
            }
        } finally {
            BINDING.remove(key);
        }
    }

    private IllegalStateException duplicate() {
        return new IllegalStateException("runtime metrics already bound for '" + name + "'");
    }

    private static void bind(MeterRegistry registry, Tags tags, Kind kind, Counts counts) {
        outcomes(registry, "pis.scope.results", tags.and("exit", "confirmed"), counts.confirmed());
        outcomes(registry, "pis.scope.results", tags.and("exit", "unconfirmed"), counts.unconfirmed());
        FunctionCounter.builder("pis.execution.exit.unconfirmed", counts, Counts::unconfirmedExits)
                .tags(tags)
                .register(registry);
        String role = kind == Kind.GROUP ? "member" : kind == Kind.RACE ? "candidate" : "element";
        outcomes(registry, "pis.task.results", tags.and("role", role), counts.tasks());
        if (kind == Kind.GROUP || kind == Kind.COMBINED_BATCH) {
            outcomes(registry, "pis.task.results", tags.and("role", "combine"), counts.combine());
        }
    }

    private static void outcomes(MeterRegistry registry, String meter, Tags tags, Outcomes counts) {
        FunctionCounter.builder(meter, counts, Outcomes::successful)
                .tags(tags.and("outcome", "success", "reason", "none"))
                .register(registry);
        for (FailureCause.Kind kind : FailureCause.Kind.values()) {
            FunctionCounter.builder(meter, counts, c -> c.failed(kind))
                    .tags(tags.and("outcome", "failed", "reason", label(kind)))
                    .register(registry);
        }
        for (CancellationReason.Kind kind : CancellationReason.Kind.values()) {
            FunctionCounter.builder(meter, counts, c -> c.cancelled(kind))
                    .tags(tags.and("outcome", "cancelled", "reason", label(kind)))
                    .register(registry);
        }
    }

    private static String label(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
