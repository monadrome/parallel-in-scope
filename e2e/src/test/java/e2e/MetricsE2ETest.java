package e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.IOException;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(45)
class MetricsE2ETest {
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
        expected.put("pis_execution_exit_unconfirmed_total{kind=race,operation=replica,runtime=default}", 1.0);
        assertEquals(expected, scrape());
    }

    private void request(String path, int status, String body) throws IOException {
        Response response = Response.get(app.endpoint().resolve(path), 20000);
        assertEquals(status, response.status);
        assertEquals(body, response.body);
    }

    // Only the fixture's counters have this grammar. Their labels are fixed enum tokens.
    private Map<String, Double> scrape() throws IOException {
        Response response = Response.get(app.endpoint().resolve("/metrics"), 20000);
        assertEquals(200, response.status);
        Map<String, Double> samples = new TreeMap<>();
        for (String line : response.body.split("\\n")) {
            if (!line.startsWith("pis_") || line.startsWith("pis_runtime_")) {
                continue;
            }
            int start = line.indexOf('{') + 1;
            int end = line.indexOf('}');
            double value = Double.parseDouble(line.substring(end + 1).trim());
            if (value != 0) {
                String[] labels = line.substring(start, end).replace("\"", "").split(",");
                Arrays.sort(labels);
                String key = line.substring(0, start) + String.join(",", labels) + "}";
                assertNull(samples.put(key, value), key);
            }
        }
        return samples;
    }
}
