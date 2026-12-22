package io.github.monadrome.parallelinscope.micrometer;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.collect.MapMaker;
import com.google.common.collect.Sets;
import com.google.common.util.concurrent.Monitor;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ParRuntimeStats;
import io.github.monadrome.parallelinscope.ParRuntimeStats.Counts;
import io.github.monadrome.parallelinscope.ParRuntimeStats.Kind;
import io.github.monadrome.parallelinscope.ParRuntimeStats.Outcomes;
import io.github.monadrome.parallelinscope.ParRuntimeStats.SizeBucket;
import io.github.monadrome.parallelinscope.ParRuntimeStats.TaskTimings;
import io.github.monadrome.parallelinscope.ParRuntimeStats.Timer;
import io.github.monadrome.parallelinscope.ParRuntimeStats.Timings;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.FunctionTimer;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.binder.MeterBinder;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

/**
 * Exposes a statistics-enabled runtime through application-owned registries. Bind once at startup.
 * Keep the runtime alive for the lifetime of its meters. Reserve the {@code pis.} namespace and
 * preserve the tag keys and values when configuring filters. Configure composite registries
 * before binding and bind at the root. Keep the registry topology stable.
 */
public final class ParRuntimeMetrics implements MeterBinder {
    // Registry filters may reject every meter, so the meters themselves cannot identify bindings.
    // Weak identity keys and values containing only names leave registry lifetime with the caller.
    private static final Monitor BINDINGS = new Monitor();
    private static final ConcurrentMap<MeterRegistry, Set<String>> BOUND =
            new MapMaker().weakKeys().makeMap();
    private final ParRuntime runtime;
    private final String name;
    private final boolean reasons;

    /** Uses the runtime tag {@code default} for a single runtime. */
    public ParRuntimeMetrics(ParRuntime runtime) {
        this(runtime, "default");
    }

    /** Uses a stable runtime name unique within each registry. */
    public ParRuntimeMetrics(ParRuntime runtime, String name) {
        this(runtime, name, false);
    }

    private ParRuntimeMetrics(ParRuntime runtime, String name, boolean reasons) {
        this.runtime = checkNotNull(runtime, "runtime cannot be null");
        checkArgument(
                !checkNotNull(name, "runtime name cannot be null").trim().isEmpty(), "runtime name cannot be blank");
        this.name = name;
        this.reasons = reasons;
    }

    /**
     * Returns a binder that splits failures and cancellations by their frozen reasons.
     * The default binder aggregates each outcome under {@code reason=all}. Successful
     * outcomes always use {@code reason=none}. Configure the binder before binding.
     */
    public ParRuntimeMetrics withReasons() {
        return new ParRuntimeMetrics(runtime, name, true);
    }

    /**
     * Binds cumulative counts, optional timings and live diagnostic gauges. Cumulative data
     * includes calls made before binding. The registry chooses whether to report totals
     * or interval changes.
     * Names are reserved for the lifetime of the registry, even if filters deny all meters
     * or meters are later removed. Registration failures propagate and may leave a partial
     * binding. Use a fresh registry after failed startup.
     *
     * @throws IllegalStateException if statistics are disabled or this runtime name is already in use
     */
    @Override
    public void bindTo(MeterRegistry registry) {
        ParRuntimeStats stats = runtime.stats();
        Set<MeterRegistry> destinations = Sets.newIdentityHashSet();
        collect(checkNotNull(registry, "registry cannot be null"), destinations);
        reserve(destinations);
        Tags tags = Tags.of("runtime", name);
        Gauge.builder(
                        "pis.runtime.admissions.active",
                        runtime,
                        r -> r.snapshot().activeAdmissions())
                .tags(tags)
                .register(registry);
        Gauge.builder("pis.runtime.runs.undrained", runtime, r -> r.snapshot().undrainedBatches())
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
    }

    // A composite registers meters in every child. A shared child may be reachable by several paths.
    private void collect(MeterRegistry registry, Set<MeterRegistry> destinations) {
        if (!destinations.add(registry)) {
            return;
        }
        // A child attached after another binder ran may already contain inherited meters.
        if (registry.getMeters().stream()
                .anyMatch(meter -> meter.getId().getName().startsWith("pis.")
                        && name.equals(meter.getId().getTag("runtime")))) {
            throw duplicate();
        }
        if (registry instanceof CompositeMeterRegistry) {
            for (MeterRegistry child : ((CompositeMeterRegistry) registry).getRegistries()) {
                collect(child, destinations);
            }
        }
    }

    // Commit all names together. Neither registry methods nor filters run under this monitor.
    private void reserve(Set<MeterRegistry> destinations) {
        BINDINGS.enter();
        try {
            for (MeterRegistry registry : destinations) {
                Set<String> names = BOUND.get(registry);
                if (names != null && names.contains(name)) {
                    throw duplicate();
                }
            }
            for (MeterRegistry registry : destinations) {
                BOUND.computeIfAbsent(registry, ignored -> new HashSet<>()).add(name);
            }
        } finally {
            BINDINGS.leave();
        }
    }

    private IllegalStateException duplicate() {
        return new IllegalStateException("runtime metrics already bound for '" + name + "'");
    }

    private void bind(MeterRegistry registry, Tags tags, Kind kind, Counts counts) {
        outcomes(registry, "pis.scope.results", tags.and("exit", "confirmed"), counts.confirmed());
        outcomes(registry, "pis.scope.results", tags.and("exit", "unconfirmed"), counts.unconfirmed());
        FunctionCounter.builder("pis.execution.exit.unconfirmed", counts, Counts::unconfirmedExits)
                .tags(tags)
                .register(registry);
        for (SizeBucket size : SizeBucket.values()) {
            FunctionCounter.builder("pis.scope.size", counts, c -> c.size(size))
                    .tags(tags.and("range", size.range()))
                    .register(registry);
        }
        String role = kind == Kind.GROUP ? "member" : kind == Kind.RACE ? "candidate" : "element";
        Tags taskTags = tags.and("role", role);
        boolean hasCombine = kind == Kind.GROUP || kind == Kind.COMBINED_BATCH;
        outcomes(registry, "pis.task.results", taskTags, counts.tasks());
        if (hasCombine) {
            outcomes(registry, "pis.task.results", tags.and("role", "combine"), counts.combine());
        }
        if (runtime.stats().timingsEnabled()) {
            Timings timings = counts.timings();
            timer(registry, "pis.scope.duration", tags, timings.scopeDuration());
            timer(registry, "pis.scope.cleanup.duration", tags, timings.cleanupDuration());
            taskTimings(registry, taskTags, timings.tasks());
            if (hasCombine) {
                taskTimings(registry, tags.and("role", "combine"), timings.combine());
            }
        }
    }

    private static void taskTimings(MeterRegistry registry, Tags tags, TaskTimings tasks) {
        timer(registry, "pis.task.wait.duration", tags, tasks.waitDuration());
        timer(registry, "pis.task.pre.submission.duration", tags, tasks.preSubmissionDuration());
        timer(registry, "pis.task.dispatch.duration", tags, tasks.dispatchDuration());
        timer(registry, "pis.task.execution.duration", tags, tasks.executionDuration());
        FunctionCounter.builder("pis.task.never.started", tasks, TaskTimings::neverStarted)
                .tags(tags)
                .register(registry);
        FunctionCounter.builder("pis.task.observation.missing", tasks, TaskTimings::missingObservations)
                .tags(tags)
                .register(registry);
        FunctionCounter.builder("pis.task.untimed", tasks, TaskTimings::untimed)
                .tags(tags)
                .register(registry);
    }

    private static void timer(MeterRegistry registry, String meter, Tags tags, Timer samples) {
        FunctionTimer.builder(meter, samples, Timer::count, Timer::totalNanos, TimeUnit.NANOSECONDS)
                .tags(tags)
                .register(registry);
    }

    private void outcomes(MeterRegistry registry, String meter, Tags tags, Outcomes counts) {
        FunctionCounter.builder(meter, counts, Outcomes::successful)
                .tags(tags.and("outcome", "success", "reason", "none"))
                .register(registry);
        if (!reasons) {
            FunctionCounter.builder(meter, counts, Outcomes::failed)
                    .tags(tags.and("outcome", "failed", "reason", "all"))
                    .register(registry);
            FunctionCounter.builder(meter, counts, Outcomes::cancelled)
                    .tags(tags.and("outcome", "cancelled", "reason", "all"))
                    .register(registry);
            return;
        }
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
