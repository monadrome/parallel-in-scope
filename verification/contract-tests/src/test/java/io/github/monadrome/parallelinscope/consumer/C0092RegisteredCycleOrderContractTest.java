package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.monadrome.parallelinscope.ExecutorDependencyReport.Component;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0092")
class C0092RegisteredCycleOrderContractTest extends DependencyReportFixture {
    @Test // CONTRACT-TDD-006
    void componentsAndMembersFollowRegistrationOrder() {
        ParId singleton = ParId.of("singleton");
        ParId first = ParId.of("first");
        ParId second = ParId.of("second");
        ParId third = ParId.of("third");
        ParRuntime runtime = build(ParRuntime.builder()
                .register(singleton, directExecutor())
                .register(first, directExecutor())
                .register(second, directExecutor())
                .register(third, directExecutor()));

        admit(runtime.par(third), runtime.par(second));
        admit(runtime.par(second), runtime.par(first));
        admit(runtime.par(first), runtime.par(third));
        admit(runtime.par(singleton), runtime.par(singleton));
        admit(runtime.par(singleton), runtime.par(first));

        List<Component> components = runtime.executorDependencyReport().cyclicComponents();
        assertEquals(2, components.size());
        assertEquals(
                Collections.singletonList(ids(singleton)), components.get(0).members());
        Component ring = components.get(1);
        assertEquals(Arrays.asList(ids(first), ids(second), ids(third)), ring.members());

        List<? extends Set<ParId>> cycle = ring.cycle();
        assertEquals(3, cycle.size());
        assertEquals(new HashSet<>(ring.members()), new HashSet<>(cycle));
        assertEquals(ids(third), cycle.get((cycle.indexOf(ids(first)) + 1) % cycle.size()));
        assertEquals(ids(second), cycle.get((cycle.indexOf(ids(third)) + 1) % cycle.size()));
        assertEquals(ids(first), cycle.get((cycle.indexOf(ids(second)) + 1) % cycle.size()));
    }
}
