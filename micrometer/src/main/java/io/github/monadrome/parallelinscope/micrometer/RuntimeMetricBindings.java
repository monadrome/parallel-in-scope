package io.github.monadrome.parallelinscope.micrometer;

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.collect.MapMaker;
import com.google.common.collect.Sets;
import com.google.common.util.concurrent.Monitor;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import java.lang.ref.WeakReference;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentMap;

/** A runtime may bind each family once under the same registry name, in either order. */
enum RuntimeMetricBindings {
    RESULTS,
    LIFECYCLE;

    private static final Monitor BINDINGS = new Monitor();
    private static final ConcurrentMap<MeterRegistry, Map<String, Reservation>> BOUND =
            new MapMaker().weakKeys().makeMap();

    private static final class Reservation {
        final WeakReference<ParRuntime> owner;
        final EnumSet<RuntimeMetricBindings> families = EnumSet.noneOf(RuntimeMetricBindings.class);

        Reservation(ParRuntime runtime) {
            owner = new WeakReference<>(runtime);
        }
    }

    void reserve(ParRuntime runtime, String name, MeterRegistry registry) {
        Set<MeterRegistry> destinations = Sets.newIdentityHashSet();
        collect(checkNotNull(registry, "registry cannot be null"), destinations);
        Set<MeterRegistry> occupied = Sets.newIdentityHashSet();
        for (MeterRegistry target : destinations) {
            // A child added later may already contain inherited meters without a reservation.
            if (target.getMeters().stream()
                    .anyMatch(meter -> meter.getId().getName().startsWith("pis.")
                            && name.equals(meter.getId().getTag("runtime")))) {
                occupied.add(target);
            }
        }

        // Filters may deny all meters. Claim the graph atomically without calling registry code under the monitor.
        BINDINGS.enter();
        try {
            for (MeterRegistry target : destinations) {
                Map<String, Reservation> names = BOUND.get(target);
                Reservation claim = names == null ? null : names.get(name);
                if (claim == null
                        ? occupied.contains(target)
                        : claim.owner.get() != runtime || claim.families.contains(this)) {
                    throw new IllegalStateException("runtime metrics already bound for '" + name + "'");
                }
            }
            for (MeterRegistry target : destinations) {
                BOUND.computeIfAbsent(target, ignored -> new HashMap<>())
                        .computeIfAbsent(name, ignored -> new Reservation(runtime))
                        .families
                        .add(this);
            }
        } finally {
            BINDINGS.leave();
        }
    }

    private static void collect(MeterRegistry registry, Set<MeterRegistry> destinations) {
        if (destinations.add(registry) && registry instanceof CompositeMeterRegistry) {
            for (MeterRegistry child : ((CompositeMeterRegistry) registry).getRegistries()) {
                collect(child, destinations);
            }
        }
    }
}
