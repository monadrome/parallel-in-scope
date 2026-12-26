package e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.micrometer.ParRuntimeMetrics;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Test;

class MultipleRuntimesTest {
    @Test
    void sharedRegistryKeepsDefaultAndNamedRuntimesSeparate() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        ParId io = ParId.of("io");
        ParRuntime.Builder builder = ParRuntime.builder().register(io, executor).recordStats();
        try (ParRuntime foreground = builder.build();
                ParRuntime background = builder.recordTimings().build()) {
            new ParRuntimeMetrics(foreground).bindTo(registry);
            assertThrows(IllegalStateException.class, () -> new ParRuntimeMetrics(background).bindTo(registry));
            new ParRuntimeMetrics(background, "background").withReasons().bindTo(registry);
            BatchOptions options = BatchOptions.timeout("request-12345", Duration.ofSeconds(5));
            foreground.par(io).batch(options).map(Arrays.asList(1, 2), i -> i).runAll();
            background
                    .par(io)
                    .batch(options)
                    .map(Arrays.asList(1, 2, 3), i -> i)
                    .runAll();
            String text = registry.scrape();
            assertEquals(73, series(text, "default"));
            assertEquals(239, series(text, "background"));
            assertTrue(text.contains("pis_runtime_runs_undrained{runtime=\"default\"} 0"));
            assertTrue(text.contains("pis_runtime_runs_undrained{runtime=\"background\"} 0"));
            String elements =
                    "pis_task_results_total{kind=\"batch\",operation=\"other\",outcome=\"success\",reason=\"none\",role=\"element\",runtime=";
            assertTrue(text.contains(elements + "\"default\"} 2"));
            assertTrue(text.contains(elements + "\"background\"} 3"));
        } finally {
            executor.shutdownNow();
            registry.close();
        }
    }

    private static long series(String scrape, String runtime) {
        return Arrays.stream(scrape.split("\n"))
                .filter(line -> line.startsWith("pis_") && line.contains("runtime=\"" + runtime + "\""))
                .count();
    }
}
