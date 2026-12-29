package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(20)
class DependencyAdmissionPropertyTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final ParId CALLER = ParId.of("caller");
    private static final ParId WORKER = ParId.of("worker");
    private static final ParId TERMINAL = ParId.of("terminal");
    private static final ParId PRODUCER = ParId.of("producer");

    @Test
    void onlyTheStructuralCallerDependsOnTheDeclaredTargets() {
        for (boolean nested : List.of(false, true)) {
            for (boolean declare : List.of(false, true)) {
                for (boolean fail : List.of(false, true)) checkAdmission(nested, declare, fail);
            }
        }
    }

    private static void checkAdmission(boolean nested, boolean declare, boolean fail) {
        var caller = MoreExecutors.newDirectExecutorService();
        var worker = MoreExecutors.newDirectExecutorService();
        var terminal = MoreExecutors.newDirectExecutorService();
        var producer = MoreExecutors.newDirectExecutorService();
        try (var runtime = ParRuntime.builder()
                .register(CALLER, caller)
                .register(WORKER, worker)
                .register(TERMINAL, terminal)
                .register(PRODUCER, producer)
                .build()) {
            List<ParId> targets = new ArrayList<>();
            Runnable inner = () -> {
                var local = runtime.par(WORKER);
                var draft = runtime.group("group", TIMEOUT).par(TaskKey.named("member"), local, () -> {
                    if (fail) throw new IllegalStateException("member");
                    return 1;
                });
                var key = TaskKey.<Integer>named("source");
                var source = Futures.immediateFuture(3);
                var members = declare ? draft.adopt(key, runtime.par(PRODUCER), source) : draft.adopt(key, source);
                var prepared = members.combineValues(TaskKey.named("combine"), runtime.par(TERMINAL), values -> 4);
                assertThat(runtime.executorDependencyReport().dependencies()).isEmpty();
                var result = prepared.runAll();
                assertThat(result.termination().successful()).isEqualTo(!fail);
                if (nested) {
                    targets.add(WORKER);
                    targets.add(TERMINAL);
                    if (declare) targets.add(PRODUCER);
                }
            };
            if (nested)
                runtime.par(CALLER)
                        .batch("outer", TIMEOUT)
                        .map(List.of(inner), task -> {
                            task.run();
                            return 1;
                        })
                        .runAll()
                        .orThrow();
            else inner.run();
            var report = runtime.executorDependencyReport();
            runtime.close();
            assertThat(runtime.executorDependencyReport().dependencies())
                    .as("nested=%s declared=%s failure=%s", nested, declare, fail)
                    .containsExactlyElementsOf(report.dependencies());
            assertThat(report.dependencies())
                    .allSatisfy(edge -> {
                        assertThat(edge.from()).containsExactly(CALLER);
                        assertThat(edge.to()).hasSize(1);
                    })
                    .extracting(edge -> edge.to().iterator().next())
                    .containsExactlyInAnyOrderElementsOf(targets);
            assertThat(report.cyclicComponents()).isEmpty();
        } finally {
            caller.shutdownNow();
            worker.shutdownNow();
            terminal.shutdownNow();
            producer.shutdownNow();
        }
    }

    @Test
    void allBatchAndGroupTerminalsSelectTheWorkerEvenWhenItsBodyFails() {
        var outer = MoreExecutors.newDirectExecutorService();
        var inner = MoreExecutors.newDirectExecutorService();
        try {
            for (var terminal : PreparedStates.Terminal.values()) {
                for (boolean fail : List.of(false, true)) {
                    try (var runtime = ParRuntime.builder()
                            .register(CALLER, outer)
                            .register(WORKER, inner)
                            .build()) {
                        var result = runtime.par(CALLER)
                                .batch("outer", TIMEOUT)
                                .map(
                                        List.of(1),
                                        i -> terminal.run(
                                                runtime.par(WORKER),
                                                SettableFuture.create(),
                                                Duration.ofSeconds(1),
                                                () -> {
                                                    if (fail) throw new IllegalArgumentException("worker");
                                                    return "ok";
                                                }))
                                .runAll()
                                .valuesOrThrow();
                        assertThat(result.get(0).successful())
                                .as("terminal=%s fail=%s", terminal, fail)
                                .isEqualTo(!fail);
                        assertThat(runtime.executorDependencyReport().dependencies())
                                .singleElement()
                                .satisfies(edge -> {
                                    assertThat(edge.from()).containsExactly(CALLER);
                                    assertThat(edge.to()).containsExactly(WORKER);
                                });
                    }
                }
            }
        } finally {
            outer.shutdownNow();
            inner.shutdownNow();
        }
    }
}
