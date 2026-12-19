package e2e;

import com.google.common.util.concurrent.Uninterruptibles;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.micrometer.ResultMetrics;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** A loopback service with its own downstream and Prometheus endpoint. */
public final class MetricsApplication implements AutoCloseable {
    private enum Operation {
        QUOTE,
        REPLICA
    }

    private static final ParId IO = ParId.of("http");
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    private final ResultMetrics<TaskBatchResult<?>> batches = ResultMetrics.batch(registry, Operation.QUOTE);
    private final ResultMetrics<BatchRaceResult<?>> races = ResultMetrics.race(registry, Operation.REPLICA);
    private final ExecutorService workers = Executors.newFixedThreadPool(2);
    private final ParRuntime runtime =
            ParRuntime.builder().register(IO, workers).build();
    private final Par par = runtime.par(IO);
    private final HttpServer downstream;
    private final HttpServer service;

    private MetricsApplication() throws IOException {
        downstream = HttpServer.create();
        service = HttpServer.create();
    }

    public static MetricsApplication start() throws IOException {
        MetricsApplication app = new MetricsApplication();
        try {
            app.downstream.createContext("/price", exchange -> send(exchange, 200, "10"));
            app.downstream.createContext("/stock", exchange -> send(exchange, 200, "7"));
            app.downstream.createContext("/unavailable", exchange -> send(exchange, 503, "offline"));
            app.service.createContext("/", app::handle);
            for (HttpServer server : Arrays.asList(app.downstream, app.service)) {
                server.bind(new InetSocketAddress("127.0.0.1", 0), 0);
                server.start();
            }
            return app;
        } catch (IOException | RuntimeException failure) {
            app.close();
            throw failure;
        }
    }

    public URI endpoint() {
        return address(service);
    }

    private static URI address(HttpServer server) {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
    }

    private void handle(HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            send(exchange, 405, "GET only");
            return;
        }
        switch (exchange.getRequestURI().getPath()) {
            case "/batch":
                quote(exchange, "/stock");
                break;
            case "/mixed":
                quote(exchange, "/unavailable");
                break;
            case "/race":
                race(exchange);
                break;
            case "/metrics":
                exchange.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4; charset=utf-8");
                send(exchange, 200, registry.scrape());
                break;
            default:
                send(exchange, 404, "unknown route");
        }
    }

    private void quote(HttpExchange exchange, String stock) throws IOException {
        TaskBatchResult<String> result = par.map(
                Arrays.asList("/price", stock),
                this::fetch,
                BatchOptions.timeout("quote", TIMEOUT).joinPolicy(JoinPolicy.AWAIT_ALL));
        batches.record(result);
        if (result.termination().successful()) {
            send(exchange, 200, String.join(",", result.valuesOrThrow()));
        } else {
            send(exchange, 502, "quote unavailable");
        }
    }

    private void race(HttpExchange exchange) throws IOException {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        BatchRaceResult<String> result;
        try {
            result = par.raceK(
                    1,
                    Arrays.asList("slow", "fast"),
                    replica -> {
                        String price = fetch("/price");
                        if (replica.equals("slow")) {
                            // Keep one execution in cleanup until the caller has its frozen result.
                            entered.countDown();
                            Uninterruptibles.awaitUninterruptibly(release, 15, TimeUnit.SECONDS);
                        } else if (!Uninterruptibles.awaitUninterruptibly(entered, 5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Slow replica did not start");
                        }
                        return price;
                    },
                    BatchOptions.timeout("replica", TIMEOUT).parallelism(2).closeGrace(Duration.ZERO));
        } finally {
            release.countDown();
        }
        races.record(result);
        if (result.termination().successful()) {
            send(exchange, 200, result.winnerValuesOrThrow().get(0));
        } else {
            send(exchange, 502, "no replica");
        }
    }

    private String fetch(String path) {
        try {
            Response response = Response.get(address(downstream).resolve(path), 3000);
            if (response.status != 200) {
                throw new IllegalStateException("Downstream returned " + response.status);
            }
            return response.body;
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        try {
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        } finally {
            exchange.close();
        }
    }

    @Override
    public void close() {
        service.stop(0);
        runtime.close();
        workers.shutdownNow();
        downstream.stop(0);
        registry.close();
    }

    public static void main(String[] args) throws IOException {
        try (MetricsApplication app = start()) {
            for (String path : Arrays.asList("/batch", "/mixed", "/race", "/metrics")) {
                Response response = Response.get(app.endpoint().resolve(path), 20000);
                System.out.println(path + " " + response.status);
                System.out.println(response.body);
            }
        }
    }
}
