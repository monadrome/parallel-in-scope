package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.ExecutorDependencyReport;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0087")
class C0087ConnectedExecutorCyclesContractTest {
    @Test
    @DisplayName("CONTRACT-TDD-004")
    public void reportsRegistrationOrderAcrossOneWayPathsBetweenCycles() {
        ParId downstreamFirst = ParId.of("downstream-z");
        ParId downstreamLast = ParId.of("downstream-a");
        ParId upstreamFirst = ParId.of("upstream-z");
        ParId upstreamMiddle = ParId.of("upstream-m");
        ParId upstreamLast = ParId.of("upstream-a");
        ParId firstRelay = ParId.of("relay-one");
        ParId secondRelay = ParId.of("relay-two");
        ParId thirdRelay = ParId.of("relay-three");

        List<ParId> registrationOrder = List.of(
                downstreamFirst,
                upstreamFirst,
                firstRelay,
                downstreamLast,
                upstreamMiddle,
                secondRelay,
                upstreamLast,
                thirdRelay);
        List<List<ParId>> admissions = List.of(
                List.of(upstreamLast, upstreamMiddle),
                List.of(upstreamMiddle, upstreamLast),
                List.of(upstreamMiddle, upstreamFirst),
                List.of(upstreamFirst, upstreamMiddle),
                List.of(upstreamLast, downstreamLast),
                List.of(downstreamLast, downstreamFirst),
                List.of(downstreamFirst, downstreamLast),
                List.of(upstreamFirst, firstRelay),
                List.of(firstRelay, downstreamFirst),
                List.of(upstreamMiddle, secondRelay),
                List.of(secondRelay, thirdRelay),
                List.of(thirdRelay, downstreamLast));

        BatchOptions outer = BatchOptions.timeout("record-dependency", Duration.ofSeconds(30));
        BatchOptions inner = BatchOptions.inheritTimeout("select-executor");
        List<ExecutorService> executors = new ArrayList<>();
        try {
            ParRuntime.Builder builder = ParRuntime.builder();
            for (ParId id : registrationOrder) {
                ExecutorService executor = Executors.newSingleThreadExecutor();
                executors.add(executor);
                builder.register(id, executor);
            }

            try (ParRuntime runtime = builder.build()) {
                for (List<ParId> admission : admissions) {
                    Par caller = runtime.par(admission.get(0));
                    Par target = runtime.par(admission.get(1));
                    caller.batch(outer)
                            .map(List.of(1), value -> {
                                target.batch(inner)
                                        .map(List.of(value), item -> item)
                                        .runAll()
                                        .orThrow();
                                return value;
                            })
                            .runAll()
                            .orThrow();
                }

                ExecutorDependencyReport report = runtime.executorDependencyReport();
                List<List<Set<ParId>>> expectedPairs = admissions.stream()
                        .map(pair -> List.of(Set.of(pair.get(0)), Set.of(pair.get(1))))
                        .collect(Collectors.toList());
                List<List<Set<ParId>>> actualPairs = report.dependencies().stream()
                        .map(pair -> List.<Set<ParId>>of(pair.from(), pair.to()))
                        .collect(Collectors.toList());
                assertThat(actualPairs).containsExactlyInAnyOrderElementsOf(expectedPairs);

                var components = report.cyclicComponents();
                assertEquals(
                        List.of(
                                List.of(Set.of(downstreamFirst), Set.of(downstreamLast)),
                                List.of(Set.of(upstreamFirst), Set.of(upstreamMiddle), Set.of(upstreamLast))),
                        components.stream()
                                .map(ExecutorDependencyReport.Component::members)
                                .collect(Collectors.toList()),
                        "cyclic components and members in registration order");

                for (ExecutorDependencyReport.Component component : components) {
                    var cycle = component.cycle();
                    assertThat(cycle).hasSizeGreaterThanOrEqualTo(2).doesNotHaveDuplicates();
                    assertThat(component.members()).containsAll(cycle);
                    for (int index = 0; index < cycle.size(); index++) {
                        int next = (index + 1) % cycle.size();
                        assertThat(actualPairs).contains(List.of(cycle.get(index), cycle.get(next)));
                    }
                }
            }
        } finally {
            executors.forEach(ExecutorService::shutdownNow);
        }
    }
}
