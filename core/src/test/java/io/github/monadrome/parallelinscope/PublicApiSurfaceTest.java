package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Modifier;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class PublicApiSurfaceTest {
    private static final String BASE_PACKAGE = "io.github.monadrome.parallelinscope";

    private static final Set<String> EXPECTED_PUBLIC_TYPES = new TreeSet<>(Arrays.asList(
            BASE_PACKAGE + ".BatchCombinedResult",
            BASE_PACKAGE + ".BatchOptions",
            BASE_PACKAGE + ".BatchRaceResult",
            BASE_PACKAGE + ".BatchStart",
            BASE_PACKAGE + ".CancellationReason",
            BASE_PACKAGE + ".CancellationReason$Kind",
            BASE_PACKAGE + ".Checkpoints",
            BASE_PACKAGE + ".CombinedBatch",
            BASE_PACKAGE + ".CombinedGroupStep",
            BASE_PACKAGE + ".Combiner",
            BASE_PACKAGE + ".ContextExecutors",
            BASE_PACKAGE + ".ExecutorDependencyReport",
            BASE_PACKAGE + ".FailureCause",
            BASE_PACKAGE + ".FailureCause$Kind",
            BASE_PACKAGE + ".GroupStart",
            BASE_PACKAGE + ".GroupStep",
            BASE_PACKAGE + ".GroupValues",
            BASE_PACKAGE + ".ImmediateResult",
            BASE_PACKAGE + ".JoinPolicy",
            BASE_PACKAGE + ".MappedBatch",
            BASE_PACKAGE + ".ParRuntime",
            BASE_PACKAGE + ".ParRuntimeSnapshot",
            BASE_PACKAGE + ".ParRuntimeStats",
            BASE_PACKAGE + ".ParRuntimeStats$Counts",
            BASE_PACKAGE + ".ParRuntimeStats$Kind",
            BASE_PACKAGE + ".ParRuntimeStats$Outcomes",
            BASE_PACKAGE + ".ParRuntimeStats$SizeBucket",
            BASE_PACKAGE + ".ParRuntimeStats$TaskTimings",
            BASE_PACKAGE + ".ParRuntimeStats$Timer",
            BASE_PACKAGE + ".ParRuntimeStats$Timings",
            BASE_PACKAGE + ".ScopeContext",
            BASE_PACKAGE + ".ScopeLifecycleMetrics",
            BASE_PACKAGE + ".ScopeLifecycleMetrics$Counts",
            BASE_PACKAGE + ".ScopeLifecycleMetrics$Path",
            BASE_PACKAGE + ".ScopeLifecycleMetrics$Stage",
            BASE_PACKAGE + ".ScopeLifecycleMetrics$WaitOutcome",
            BASE_PACKAGE + ".ScopeLocal",
            BASE_PACKAGE + ".ScopeStart",
            BASE_PACKAGE + ".ScopeTermination",
            BASE_PACKAGE + ".ScopeTermination$Kind",
            BASE_PACKAGE + ".LeanCancellationException",
            BASE_PACKAGE + ".Par",
            BASE_PACKAGE + ".ParId",
            BASE_PACKAGE + ".TaskBatchResult",
            BASE_PACKAGE + ".TaskExitObservation",
            BASE_PACKAGE + ".TaskGroupResult",
            BASE_PACKAGE + ".TaskId",
            BASE_PACKAGE + ".TaskKey",
            BASE_PACKAGE + ".TaskOptions",
            BASE_PACKAGE + ".TaskTermination",
            BASE_PACKAGE + ".TaskTermination$Kind",
            // Nested types are named with the binary '$' separator; the visibility of a nested
            // type is part of the API just like a top-level one, so it is pinned here too.
            BASE_PACKAGE + ".Checkpoints$Registration",
            BASE_PACKAGE + ".ExecutorDependencyReport$Component",
            BASE_PACKAGE + ".ExecutorDependencyReport$Dependency",
            BASE_PACKAGE + ".ParRuntime$Builder",
            BASE_PACKAGE + ".TaskId$GroupRun",
            BASE_PACKAGE + ".TaskId$Unit"));

    @Test
    void publicTypesMatchTheReviewedApi() throws Exception {
        Set<String> actual = declaredClassNames().stream()
                .filter(PublicApiSurfaceTest::isPublic)
                .collect(Collectors.toCollection(TreeSet::new));

        assertThat(actual).isEqualTo(EXPECTED_PUBLIC_TYPES);
    }

    @Test
    void scopeKeysAndDeclarationsExposeTheReviewedMethods() {
        assertThat(Arrays.stream(ScopeLocal.class.getDeclaredMethods())
                        .filter(method -> Modifier.isPublic(method.getModifiers()))
                        .map(java.lang.reflect.Method::getName))
                .containsExactlyInAnyOrder("named", "get", "find");
        assertThat(Arrays.stream(ScopeContext.class.getDeclaredMethods())
                        .filter(method ->
                                Modifier.isPublic(method.getModifiers()) && Modifier.isStatic(method.getModifiers()))
                        .map(java.lang.reflect.Method::getName))
                .containsExactlyInAnyOrder("empty", "capture");
        for (Class<?> type :
                new Class<?>[] {ScopeStart.class, GroupStart.class, BatchStart.class, BatchOptions.class}) {
            assertThat(Arrays.stream(type.getMethods()).map(java.lang.reflect.Method::getName))
                    .contains(
                            "binding",
                            "inheritAll",
                            "inheritNone",
                            "inheritOnly",
                            "inheritExcept",
                            "baseContext",
                            "revokeBindingsOnClose")
                    .doesNotContain("where", "without", "context", "selectInputs");
        }
    }

    @Test
    void executionSurfaceOnlyExposesTerminalResults() {
        assertThat(Arrays.stream(Par.class.getMethods()).map(java.lang.reflect.Method::getName))
                .contains("batch", "batchInheriting")
                .doesNotContain("submit", "submitBatch", "map", "mapAndCombine", "raceK");
        for (Class<?> type : new Class<?>[] {GroupStart.class, GroupStep.class, CombinedGroupStep.class}) {
            assertThat(Arrays.stream(type.getMethods()).map(java.lang.reflect.Method::getName))
                    .contains("runAll")
                    .doesNotContain("submitAll");
        }
        for (Class<?> type : new Class<?>[] {ImmediateResult.class, TaskBatchResult.class, TaskGroupResult.class}) {
            assertThat(java.util.concurrent.Future.class.isAssignableFrom(type)).isFalse();
            assertThat(AutoCloseable.class.isAssignableFrom(type)).isFalse();
            assertThat(Arrays.stream(type.getMethods()).map(java.lang.reflect.Method::getName))
                    .doesNotContain("cancel", "close", "awaitExecutionExit", "completionFuture", "submitCanceller");
        }
    }

    private static Set<String> declaredClassNames() throws Exception {
        URI location = ParRuntime.class
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI();
        Path packageRoot = Paths.get(location).resolve(BASE_PACKAGE.replace('.', '/'));
        try (Stream<Path> paths = Files.walk(packageRoot)) {
            return paths.filter(Files::isRegularFile)
                    .map(packageRoot::relativize)
                    .map(Path::toString)
                    .filter(name -> name.endsWith(".class"))
                    // Named nested types stay in (their visibility is API); anonymous, local, and
                    // synthetic classes are compiler output, not declared types.
                    .filter(name -> !name.matches(".*\\$\\d.*"))
                    .filter(name -> !name.endsWith("package-info.class"))
                    .map(name -> BASE_PACKAGE + "."
                            + name.substring(0, name.length() - 6).replace('/', '.'))
                    .collect(Collectors.toCollection(TreeSet::new));
        }
    }

    private static boolean isPublic(String className) {
        try {
            return Modifier.isPublic(Class.forName(className, false, ParRuntime.class.getClassLoader())
                    .getModifiers());
        } catch (ClassNotFoundException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
