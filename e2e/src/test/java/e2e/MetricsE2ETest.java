package e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.ParRuntimeStats;
import java.io.IOException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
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
            addMeasurements(expected, ParRuntimeStats.Kind.BATCH, "quote", "element", i, 2 * i, "2-4");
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
        addMeasurements(expected, ParRuntimeStats.Kind.BATCH, "quote", "element", 1, 2, "2-4");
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
        addMeasurements(expected, ParRuntimeStats.Kind.RACE, "replica", "candidate", 1, 1, "2-4");
        expected.put("pis_task_untimed_total{kind=race,operation=replica,role=candidate,runtime=default}", 1.0);
        expected.put(
                "pis_task_observation_missing_total{kind=race,operation=replica,role=candidate,runtime=default}", 1.0);
        expected.put("pis_execution_exit_unconfirmed_total{kind=race,operation=replica,runtime=default}", 1.0);
        assertEquals(expected, scrape());
    }

    @Test
    void cartRefillsTheWindowAndCombinesPricesInRequestOrder() throws IOException {
        request("/cart/book,pen,book,pen", 200, "prices=[10, 3, 10, 3] total=26");
        Map<String, Double> expected = new TreeMap<>();
        expected.put(
                "pis_scope_results_total{exit=confirmed,kind=combined_batch,operation=cart,outcome=success,reason=none,runtime=default}",
                1.0);
        expected.put(
                "pis_task_results_total{kind=combined_batch,operation=cart,outcome=success,reason=none,role=element,runtime=default}",
                4.0);
        expected.put(
                "pis_task_results_total{kind=combined_batch,operation=cart,outcome=success,reason=none,role=combine,runtime=default}",
                1.0);
        addMeasurements(expected, ParRuntimeStats.Kind.COMBINED_BATCH, "cart", "element", 1, 4, "5-16");
        addCombineMeasurements(expected, ParRuntimeStats.Kind.COMBINED_BATCH, "cart", 1);
        assertEquals(expected, scrape());
    }

    @Test
    void failedCartStillPricesLaterItemsButSkipsTheTotal() throws IOException {
        request("/cart/offline,pen,book,pen", 502, "cart unavailable");
        Map<String, Double> expected = new TreeMap<>();
        expected.put(
                "pis_scope_results_total{exit=confirmed,kind=combined_batch,operation=cart,outcome=failed,reason=user_code_failure,runtime=default}",
                1.0);
        expected.put(
                "pis_task_results_total{kind=combined_batch,operation=cart,outcome=success,reason=none,role=element,runtime=default}",
                3.0);
        expected.put(
                "pis_task_results_total{kind=combined_batch,operation=cart,outcome=failed,reason=user_code_failure,role=element,runtime=default}",
                1.0);
        addSkippedCombine(expected, "combined_batch", "cart");
        addMeasurements(expected, ParRuntimeStats.Kind.COMBINED_BATCH, "cart", "element", 1, 4, "5-16");
        assertEquals(expected, scrape());
    }

    @Test
    void checkoutDistinguishesAnOutageFromAValidStockDecisionAndRecovers() throws IOException {
        request("/checkout/offline/1", 502, "checkout unavailable");
        Map<String, Double> expected = new TreeMap<>();
        expected.put(
                "pis_scope_results_total{exit=confirmed,kind=group,operation=checkout,outcome=failed,reason=user_code_failure,runtime=default}",
                1.0);
        expected.put(
                "pis_task_results_total{kind=group,operation=checkout,outcome=failed,reason=user_code_failure,role=member,runtime=default}",
                1.0);
        addSkippedCombine(expected, "group", "checkout");
        checkCheckoutTotals(expected, 0);

        request("/checkout/pen/13", 409, "insufficient stock available=12");
        checkCheckoutTotals(expected, 1);
        request("/checkout/pen/12", 200, "quantity=12 total=36");
        checkCheckoutTotals(expected, 2);
        request("/checkout/book/01", 400, "expected product and quantity 1-99");
        assertEquals(expected, scrape());
    }

    @Test
    void acceptsTheCartLimitAndQuotesDoNotReserveStock() throws IOException {
        request("/cart/pen,book,pen,pen,book,pen,pen,pen", 200, "prices=[3, 10, 3, 3, 10, 3, 3, 3] total=38");
        request("/checkout/book/7", 200, "quantity=7 total=70");
        request("/checkout/book/7", 200, "quantity=7 total=70");
        request("/checkout/book/8", 409, "insufficient stock available=7");
        request("/checkout/book/99", 409, "insufficient stock available=7");
    }

    @Test
    void invalidCartKeepsExistingMetricsAndLabels() throws IOException {
        request("/cart/book", 200, "prices=[10] total=10");
        Set<String> before = countSamples();
        assertEquals(before, countSamples());
        request("/cart/unknownproduct", 400, "invalid cart item");
        assertEquals(before, countSamples());
    }

    private Set<String> countSamples() throws IOException {
        Response response = Response.get(app.endpoint().resolve("/metrics"), 20000);
        assertEquals(200, response.status);
        assertFalse(response.body.contains("unknownproduct"));
        Set<String> counts = new TreeSet<>();
        for (String line : response.body.split("\n")) {
            if (line.startsWith("pis_") && (line.contains("_total{") || line.contains("_count{"))) {
                counts.add(line);
            }
        }
        assertFalse(counts.isEmpty());
        return counts;
    }

    @Test
    void badInputsNeverStartWork() throws IOException {
        request("/cart/", 400, "invalid cart item");
        request("/cart/book,,pen", 400, "invalid cart item");
        request("/cart/book,", 400, "invalid cart item");
        request("/cart/pen,unknown", 400, "invalid cart item");
        request("/cart/book,pen,book,pen,book,pen,book,pen,book", 400, "cart limit is 8");
        for (String order : Arrays.asList("book", "unknown/1", "book/0", "pen/100", "pen/-1", "book/1.5", "book/1/2")) {
            request("/checkout/" + order, 400, "expected product and quantity 1-99");
        }
        request("/unknown", 404, "unknown route");
        assertEquals(new TreeMap<>(), scrape());
    }

    private void checkCheckoutTotals(Map<String, Double> expected, int decisions) throws IOException {
        if (decisions > 0) {
            expected.put(
                    "pis_scope_results_total{exit=confirmed,kind=group,operation=checkout,outcome=success,reason=none,runtime=default}",
                    (double) decisions);
            expected.put(
                    "pis_task_results_total{kind=group,operation=checkout,outcome=success,reason=none,role=combine,runtime=default}",
                    (double) decisions);
            addCombineMeasurements(expected, ParRuntimeStats.Kind.GROUP, "checkout", decisions);
        }
        // Stock still succeeds when the price service fails.
        expected.put(
                "pis_task_results_total{kind=group,operation=checkout,outcome=success,reason=none,role=member,runtime=default}",
                1.0 + 2 * decisions);
        addMeasurements(
                expected, ParRuntimeStats.Kind.GROUP, "checkout", "member", decisions + 1, 2 * (decisions + 1), "2-4");
        assertEquals(expected, scrape());
    }

    private static void addSkippedCombine(Map<String, Double> expected, String kind, String operation) {
        String common = "{kind=" + kind + ",operation=" + operation;
        String role = ",role=combine,runtime=default}";
        expected.put("pis_task_results_total" + common + ",outcome=cancelled,reason=aborted_by_fail_fast" + role, 1.0);
        expected.put("pis_task_never_started_total" + common + role, 1.0);
        expected.put("pis_task_untimed_total" + common + role, 1.0);
    }

    private void addCombineMeasurements(
            Map<String, Double> expected, ParRuntimeStats.Kind kind, String operation, int count) {
        String task = "{kind=" + kind.name().toLowerCase(Locale.ROOT) + ",operation=" + operation
                + ",role=combine,runtime=default}";
        addTaskMeasurements(
                expected,
                task,
                count,
                app.stats().scope(operation, kind).timings().combine());
    }

    private void addMeasurements(
            Map<String, Double> expected,
            ParRuntimeStats.Kind kind,
            String operation,
            String role,
            double scopes,
            double observed,
            String sizeRange) {
        String common = "{kind=" + kind.name().toLowerCase(Locale.ROOT) + ",operation=" + operation;
        String scope = common + ",runtime=default}";
        String task = common + ",role=" + role + ",runtime=default}";
        expected.put("pis_scope_size_total" + common + ",range=" + sizeRange + ",runtime=default}", scopes);

        // Capture totals before the first scrape so another scrape must reproduce the same sums.
        ParRuntimeStats.Timings times = app.stats().scope(operation, kind).timings();
        addTimer(expected, "pis_scope_duration_seconds_count" + scope, scopes, times.scopeDuration());
        addTimer(expected, "pis_scope_cleanup_duration_seconds_count" + scope, scopes, times.cleanupDuration());
        addTaskMeasurements(expected, task, observed, times.tasks());
    }

    private void addTaskMeasurements(
            Map<String, Double> expected, String task, double observed, ParRuntimeStats.TaskTimings times) {
        addTimer(expected, "pis_task_wait_duration_seconds_count" + task, observed, times.waitDuration());
        addTimer(
                expected,
                "pis_task_pre_submission_duration_seconds_count" + task,
                observed,
                times.preSubmissionDuration());
        addTimer(expected, "pis_task_dispatch_duration_seconds_count" + task, observed, times.dispatchDuration());
        assertEquals(
                times.waitDuration().totalNanos(),
                times.preSubmissionDuration().totalNanos()
                        + times.dispatchDuration().totalNanos(),
                0.01);
        addTimer(expected, "pis_task_execution_duration_seconds_count" + task, observed, times.executionDuration());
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
        // Four named operations plus the fallback. No new series per product or request.
        assertEquals(5 * 236, series);
        assertEquals(5 * 32, sums.size());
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
