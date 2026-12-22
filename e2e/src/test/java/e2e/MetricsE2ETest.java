package e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.ParRuntimeStats;
import java.io.IOException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(45)
class MetricsE2ETest {
    private final Map<String, Double> expectedNanos = new TreeMap<>();
    private MetricsApplication app;

    @BeforeEach
    void start() throws IOException {
        app = MetricsApplication.start();
    }

    @AfterEach
    void stop() {
        if (app != null) {
            app.close();
        }
    }

    @Test
    void repeatedQuotesAccumulateOncePerRequestAndScrapesAreReadOnly() throws IOException {
        Map<String, Double> expected = new TreeMap<>();
        assertEquals(expected, scrape());
        for (int i = 1; i <= 2; i++) {
            request("/batch", 200, "10,7");
            expected.put(
                    "pis_scope_results_total{exit=confirmed,kind=batch,operation=quote,outcome=success,reason=none,runtime=default}",
                    (double) i);
            expected.put(
                    "pis_task_results_total{kind=batch,operation=quote,outcome=success,reason=none,role=element,runtime=default}",
                    2.0 * i);
            addMeasurements(expected, ParRuntimeStats.Kind.BATCH, "quote", "element", i, 2 * i);
            assertEquals(expected, scrape());
        }
        assertEquals(expected, scrape());
    }

    @Test
    void failedQuoteRetainsTheSuccessfulSibling() throws IOException {
        request("/mixed", 502, "quote unavailable");
        Map<String, Double> expected = new TreeMap<>();
        expected.put(
                "pis_scope_results_total{exit=confirmed,kind=batch,operation=quote,outcome=failed,reason=user_code_failure,runtime=default}",
                1.0);
        expected.put(
                "pis_task_results_total{kind=batch,operation=quote,outcome=failed,reason=user_code_failure,role=element,runtime=default}",
                1.0);
        expected.put(
                "pis_task_results_total{kind=batch,operation=quote,outcome=success,reason=none,role=element,runtime=default}",
                1.0);
        addMeasurements(expected, ParRuntimeStats.Kind.BATCH, "quote", "element", 1, 2);
        assertEquals(expected, scrape());
    }

    @Test
    void winningRaceReportsTheCancelledReplicaAndItsUnconfirmedExit() throws IOException {
        request("/race", 200, "10");
        Map<String, Double> expected = new TreeMap<>();
        expected.put(
                "pis_scope_results_total{exit=unconfirmed,kind=race,operation=replica,outcome=success,reason=none,runtime=default}",
                1.0);
        expected.put(
                "pis_task_results_total{kind=race,operation=replica,outcome=success,reason=none,role=candidate,runtime=default}",
                1.0);
        expected.put(
                "pis_task_results_total{kind=race,operation=replica,outcome=cancelled,reason=quorum_reached,role=candidate,runtime=default}",
                1.0);
        addMeasurements(expected, ParRuntimeStats.Kind.RACE, "replica", "candidate", 1, 1);
        expected.put("pis_task_untimed_total{kind=race,operation=replica,role=candidate,runtime=default}", 1.0);
        expected.put(
                "pis_task_observation_missing_total{kind=race,operation=replica,role=candidate,runtime=default}", 1.0);
        expected.put("pis_execution_exit_unconfirmed_total{kind=race,operation=replica,runtime=default}", 1.0);
        assertEquals(expected, scrape());
    }

    private void addMeasurements(
            Map<String, Double> expected,
            ParRuntimeStats.Kind kind,
            String operation,
            String role,
            double scopes,
            double observed) {
        String common = "{kind=" + kind.name().toLowerCase(Locale.ROOT) + ",operation=" + operation;
        String scope = common + ",runtime=default}";
        String task = common + ",role=" + role + ",runtime=default}";
        expected.put("pis_scope_size_total" + common + ",range=2-4,runtime=default}", scopes);

        // Capture totals before the first scrape so another scrape must reproduce the same sums.
        ParRuntimeStats.Timings times = app.stats().scope(operation, kind).timings();
        addTimer(expected, "pis_scope_duration_seconds_count" + scope, scopes, times.scopeDuration());
        addTimer(expected, "pis_scope_cleanup_duration_seconds_count" + scope, scopes, times.cleanupDuration());
        addTimer(
                expected,
                "pis_task_wait_duration_seconds_count" + task,
                observed,
                times.tasks().waitDuration());
        addTimer(
                expected,
                "pis_task_pre_submission_duration_seconds_count" + task,
                observed,
                times.tasks().preSubmissionDuration());
        addTimer(
                expected,
                "pis_task_dispatch_duration_seconds_count" + task,
                observed,
                times.tasks().dispatchDuration());
        assertEquals(
                times.tasks().waitDuration().totalNanos(),
                times.tasks().preSubmissionDuration().totalNanos()
                        + times.tasks().dispatchDuration().totalNanos(),
                0.01);
        addTimer(
                expected,
                "pis_task_execution_duration_seconds_count" + task,
                observed,
                times.tasks().executionDuration());
    }

    private void addTimer(Map<String, Double> expected, String key, double count, ParRuntimeStats.Timer timer) {
        expected.put(key, count);
        expectedNanos.put(key, timer.totalNanos());
    }

    private void request(String path, int status, String body) throws IOException {
        Response response = Response.get(app.endpoint().resolve(path), 20000);
        assertEquals(status, response.status);
        assertEquals(body, response.body);
    }

    // The fixture only uses labels without escaped characters or embedded commas.
    private Map<String, Double> scrape() throws IOException {
        Response response = Response.get(app.endpoint().resolve("/metrics"), 20000);
        assertEquals(200, response.status);
        Map<String, Double> samples = new TreeMap<>();
        Map<String, Double> sums = new TreeMap<>();
        int series = 0;
        for (String line : response.body.split("\\n")) {
            if (!line.startsWith("pis_") || line.startsWith("pis_runtime_")) {
                continue;
            }
            series++;
            int start = line.indexOf('{') + 1;
            int end = line.indexOf('}');
            double value = Double.parseDouble(line.substring(end + 1).trim());
            if (value != 0 || line.contains("_seconds_sum{")) {
                String[] labels = line.substring(start, end).replace("\"", "").split(",");
                Arrays.sort(labels);
                String key = line.substring(0, start) + String.join(",", labels) + "}";
                if (key.contains("_seconds_sum{")) {
                    assertNull(sums.put(key.replace("_sum{", "_count{"), value), key);
                } else {
                    assertNull(samples.put(key, value), key);
                }
            }
        }
        assertEquals(708, series);
        assertEquals(96, sums.size());
        sums.forEach((key, seconds) -> {
            if (samples.containsKey(key)) {
                assertTrue(Double.isFinite(seconds) && seconds >= 0, key);
                assertTrue(expectedNanos.containsKey(key), key);
                assertEquals(expectedNanos.get(key), seconds * 1_000_000_000.0, 0.01, key);
                if (key.startsWith("pis_scope_duration_")) {
                    String cleanup = key.replace("pis_scope_duration_", "pis_scope_cleanup_duration_");
                    assertEquals(samples.get(key), samples.get(cleanup), key);
                    assertTrue(sums.containsKey(cleanup), cleanup);
                    assertTrue(seconds >= sums.get(cleanup), key);
                }
            } else {
                assertEquals(0.0, seconds.doubleValue(), key);
            }
        });
        for (String key : samples.keySet()) {
            if (key.contains("_seconds_count{")) {
                assertTrue(sums.containsKey(key), key);
            }
        }
        return samples;
    }
}
