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
import io.github.monadrome.parallelinscope.ParRuntimeStats;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import io.github.monadrome.parallelinscope.micrometer.ParRuntimeMetrics;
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
    private static final ParId IO = ParId.of("http");
    static final Duration TIMEOUT = Duration.ofSeconds(10);
    private final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    private final ExecutorService workers = Executors.newFixedThreadPool(2);
    private final ParRuntime runtime = ParRuntime.builder()
            .register(IO, workers)
            .recordStats("quote", "replica", "cart", "checkout")
            .recordTimings()
            .build();
    private final Par par = runtime.par(IO);
    private final Storefront store = new Storefront(runtime, par, path -> Integer.parseInt(fetch(path)));
    private HttpServer downstream;
    private HttpServer service;

    private MetricsApplication() {}

    interface ServerFactory {
        HttpServer create(InetSocketAddress address, int backlog) throws IOException;
    }

    public static MetricsApplication start() throws IOException {
        return start(HttpServer::create);
    }

    static MetricsApplication start(ServerFactory servers) throws IOException {
        MetricsApplication app = new MetricsApplication();
        try {
            new ParRuntimeMetrics(app.runtime).withReasons().bindTo(app.registry);
            // Ask the provider to bind before it allocates a selector. An unstarted Java 8
            // server cannot release its selector through stop() if a separate bind fails.
            InetSocketAddress loopback = new InetSocketAddress("127.0.0.1", 0);
            app.downstream = servers.create(loopback, 0);
            app.downstream.createContext("/price", exchange -> send(exchange, 200, "10"));
            app.downstream.createContext("/stock", exchange -> send(exchange, 200, "7"));
            app.downstream.createContext("/pen-price", exchange -> send(exchange, 200, "3"));
            app.downstream.createContext("/pen-stock", exchange -> send(exchange, 200, "12"));
            app.downstream.createContext("/unavailable", exchange -> send(exchange, 503, "offline"));
            app.downstream.start();
            app.service = servers.create(loopback, 0);
            app.service.createContext("/", app::handle);
            app.service.start();
            return app;
        } catch (IOException | RuntimeException | Error failure) {
            app.close();
            throw failure;
        }
    }

    public URI endpoint() {
        return address(service);
    }

    ParRuntimeStats stats() {
        return runtime.stats();
    }

    private static URI address(HttpServer server) {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
    }

    private void handle(HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            send(exchange, 405, "GET only");
            return;
        }
        String path = exchange.getRequestURI().getPath();
        switch (path) {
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
                Response response = store.handle(path);
                send(exchange, response.status, response.body);
        }
    }

    private void quote(HttpExchange exchange, String stock) throws IOException {
        TaskBatchResult<String> result = par.map(
                Arrays.asList("/price", stock),
                this::fetch,
                BatchOptions.timeout("quote", TIMEOUT).joinPolicy(JoinPolicy.AWAIT_ALL));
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
        if (service != null) {
            service.stop(0);
        }
        runtime.close();
        workers.shutdownNow();
        if (downstream != null) {
            downstream.stop(0);
        }
        registry.close();
    }

    public static void main(String[] args) throws IOException {
        try (MetricsApplication app = start()) {
            String[] paths = args.length == 0
                    ? new String[] {
                        "/batch",
                        "/mixed",
                        "/race",
                        "/cart/book,pen,book,pen",
                        "/checkout/book/3",
                        "/checkout/book/8",
                        "/checkout/offline/1",
                        "/metrics"
                    }
                    : args;
            for (String path : paths) {
                if (!path.startsWith("/")) {
                    throw new IllegalArgumentException("expected a local path starting with /");
                }
                Response response = Response.get(URI.create(app.endpoint() + path.substring(1)), 20000);
                System.out.println(path + " " + response.status);
                System.out.println(response.body);
            }
        }
    }
}
