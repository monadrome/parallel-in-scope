package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.ExecutorDependencyReport;
import io.github.monadrome.parallelinscope.ExecutorDependencyReport.Dependency;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0089")
class C0089EqualExecutorAliasesContractTest extends DependencyReportFixture {
    @Test // CONTRACT-TDD-002
    void endpointsUseObjectIdentityAndIncludeEveryAlias() {
        ParId source = ParId.of("source");
        ParId sourceAlias = ParId.of("source-alias");
        ParId target = ParId.of("target");
        ParId targetAlias = ParId.of("target-alias");
        ExecutorService callerExecutor = equalDirectExecutor();
        ExecutorService targetExecutor = equalDirectExecutor();
        ParRuntime runtime = build(ParRuntime.builder()
                .register(source, callerExecutor)
                .register(target, targetExecutor)
                .register(sourceAlias, callerExecutor)
                .register(targetAlias, targetExecutor));

        admit(runtime.par(sourceAlias), runtime.par(targetAlias));

        ExecutorDependencyReport report = runtime.executorDependencyReport();
        assertDependencies(report, pair(ids(source, sourceAlias), ids(target, targetAlias)));
        assertTrue(report.cyclicComponents().isEmpty());
    }
}

/** Inline admissions complete on the calling thread. Each test owns its runtimes and executors. */
abstract class DependencyReportFixture {
    static final List<Integer> ONE = Collections.singletonList(1);
    static final BatchOptions OUTER = BatchOptions.timeout("outer", Duration.ofMinutes(5));
    static final BatchOptions INNER = BatchOptions.inheritTimeout("inner");

    private final List<ParRuntime> runtimes = new ArrayList<>();
    private final List<ExecutorService> executors = new ArrayList<>();

    @AfterEach
    void closeResources() {
        runtimes.forEach(ParRuntime::close);
        executors.forEach(ExecutorService::shutdown);
    }

    static void admit(Par caller, Par target) {
        List<Integer> values = caller.batch(OUTER)
                .map(
                        ONE,
                        value -> target.batch(INNER)
                                .map(ONE, input -> input)
                                .runAll()
                                .valuesOrThrow()
                                .get(0))
                .runAll()
                .valuesOrThrow();
        assertEquals(ONE, values);
    }

    final ParRuntime build(ParRuntime.Builder builder) {
        ParRuntime runtime = builder.build();
        runtimes.add(runtime);
        return runtime;
    }

    final ExecutorService directExecutor() {
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        executors.add(executor);
        return executor;
    }

    final ExecutorService equalDirectExecutor() {
        ExecutorService executor = new EqualDirectExecutor();
        executors.add(executor);
        return executor;
    }

    static Set<ParId> ids(ParId... ids) {
        return new HashSet<>(Arrays.asList(ids));
    }

    static List<Set<ParId>> pair(Set<ParId> from, Set<ParId> to) {
        return Arrays.asList(from, to);
    }

    @SafeVarargs
    static void assertDependencies(ExecutorDependencyReport report, List<Set<ParId>>... expected) {
        Set<List<Set<ParId>>> expectedPairs = new HashSet<>();
        for (List<Set<ParId>> dependency : expected) {
            expectedPairs.add(dependency);
        }
        List<Dependency> dependencies = report.dependencies();
        Set<List<Set<ParId>>> actualPairs = new HashSet<>();
        for (Dependency dependency : dependencies) {
            actualPairs.add(pair(dependency.from(), dependency.to()));
        }
        assertEquals(expected.length, dependencies.size());
        assertEquals(expectedPairs, actualPairs);
    }

    private static final class EqualDirectExecutor extends ForwardingExecutorService {
        private final ExecutorService executor = MoreExecutors.newDirectExecutorService();

        @Override
        protected ExecutorService delegate() {
            return executor;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof EqualDirectExecutor;
        }

        @Override
        public int hashCode() {
            return 1;
        }
    }
}
