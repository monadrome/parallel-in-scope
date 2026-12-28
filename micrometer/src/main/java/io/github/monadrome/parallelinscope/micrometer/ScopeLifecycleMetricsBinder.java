package io.github.monadrome.parallelinscope.micrometer;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static io.github.monadrome.parallelinscope.micrometer.ParRuntimeMetrics.label;
import static io.github.monadrome.parallelinscope.micrometer.ParRuntimeMetrics.timer;

import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ParRuntimeStats.Kind;
import io.github.monadrome.parallelinscope.ScopeLifecycleMetrics;
import io.github.monadrome.parallelinscope.ScopeLifecycleMetrics.Counts;
import io.github.monadrome.parallelinscope.ScopeLifecycleMetrics.Path;
import io.github.monadrome.parallelinscope.ScopeLifecycleMetrics.Stage;
import io.github.monadrome.parallelinscope.ScopeLifecycleMetrics.WaitOutcome;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.binder.MeterBinder;

/**
 * Exposes cumulative scope lifecycle metrics by kind, independent of result meter binding.
 * Use the same runtime and name with {@link ParRuntimeMetrics} to export both families.
 * Keep the runtime alive and the registry topology stable for the lifetime of the meters.
 */
public final class ScopeLifecycleMetricsBinder implements MeterBinder {
    private static final String PREFIX = "pis.scope.lifecycle.";
    private final ParRuntime runtime;
    private final String name;

    /** Uses the runtime tag {@code default}. */
    public ScopeLifecycleMetricsBinder(ParRuntime runtime) {
        this(runtime, "default");
    }

    /** Uses a stable runtime name unique within each registry. */
    public ScopeLifecycleMetricsBinder(ParRuntime runtime, String name) {
        this.runtime = checkNotNull(runtime, "runtime cannot be null");
        checkArgument(
                !checkNotNull(name, "runtime name cannot be null").trim().isEmpty(), "runtime name cannot be blank");
        this.name = name;
    }

    /**
     * Binds once at startup. Failed registration may leave partial meters and reserves the name.
     *
     * @throws IllegalStateException if collection is disabled or this binding would collide
     */
    @Override
    public void bindTo(MeterRegistry registry) {
        ScopeLifecycleMetrics metrics = runtime.scopeLifecycleMetrics();
        RuntimeMetricBindings.LIFECYCLE.reserve(runtime, name, registry);
        for (Kind kind : Kind.values()) {
            Counts counts = metrics.scope(kind);
            Tags tags = Tags.of("runtime", name, "kind", label(kind));
            FunctionCounter.builder(PREFIX + "started", counts, Counts::started)
                    .tags(tags)
                    .register(registry);
            FunctionCounter.builder(PREFIX + "delivered", counts, Counts::delivered)
                    .tags(tags)
                    .register(registry);
            FunctionCounter.builder(PREFIX + "cleanup.attempts", counts, Counts::cleanupAttempts)
                    .tags(tags)
                    .register(registry);
            FunctionCounter.builder(PREFIX + "cleanup.failures", counts, Counts::cleanupFailures)
                    .tags(tags)
                    .register(registry);
            for (Stage stage : Stage.values()) {
                Tags phase = tags.and("stage", label(stage));
                FunctionCounter.builder(PREFIX + "undelivered", counts, c -> c.undelivered(stage))
                        .tags(phase)
                        .register(registry);
                timer(registry, PREFIX + "undelivered.duration", phase, counts.undeliveredDuration(stage));
            }
            for (Path path : Path.values()) {
                for (WaitOutcome outcome : WaitOutcome.values()) {
                    FunctionCounter.builder(PREFIX + "cleanup.waits", counts, c -> c.cleanupWaits(path, outcome))
                            .tags(tags.and("path", label(path), "outcome", label(outcome)))
                            .register(registry);
                }
            }
        }
    }
}
