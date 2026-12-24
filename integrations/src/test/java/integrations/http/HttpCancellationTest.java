package integrations.http;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class HttpCancellationTest {
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration CLIENT_LIMIT = Duration.ofSeconds(15);
    private static final ParId IO = ParId.of("io");
    private final ExecutorService workers = Executors.newFixedThreadPool(2);
    private final ParRuntime runtime =
            ParRuntime.builder().register(IO, workers).build();
    private final Par io = runtime.par(IO);
    private final AtomicReference<Thread> bodyReader = new AtomicReference<>();
    private final CountDownLatch releaseServer = new CountDownLatch(1);
    private final CountDownLatch closedByAbort = new CountDownLatch(1);
    private final AtomicReference<IOException> readFailure = new AtomicReference<>();

    // The test starts the server before submitting fetch, so the worker sees the initialized server.
    private HttpServer server;

    @AfterEach
    void close() throws InterruptedException {
        releaseServer.countDown();
        if (server != null) {
            server.stop(0);
        }
        runtime.close();
        try {
            assertThat(runtime.awaitQuiescence(REQUEST_TIMEOUT)).isTrue();
        } finally {
            workers.shutdownNow();
            assertThat(workers.awaitTermination(5, SECONDS)).isTrue();
        }
    }

    @Test
    void siblingFailureAbortsTheHttpRead() throws Exception {
        startServer();
        TaskKey<Integer> slow = TaskKey.named("slow");
        IllegalStateException failure = new IllegalStateException("sibling failed");

        TaskGroupResult<Void> group = runtime.group("request", REQUEST_TIMEOUT)
                .par(slow, io, TaskOptions.inheritTimeout(), () -> fetch(CLIENT_LIMIT))
                .par(TaskKey.named("sibling"), io, () -> {
                    awaitPendingRead();
                    throw failure;
                })
                .runAll();

        assertThat(group.termination().failure()).isSameAs(failure);
        assertThat(group.resultOf(slow).cancellationReason().kind())
                .isEqualTo(CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
        assertThat(group.executionExitConfirmed()).isTrue();
        assertReadAborted();
    }

    @Test
    void raceWinnerAbortsTheLosingHttpRead() throws Exception {
        startServer();
        BatchRaceResult<Integer> race = io.raceK(
                1,
                Arrays.asList("slow", "fast"),
                replica -> {
                    if (replica.equals("slow")) {
                        return fetch(CLIENT_LIMIT);
                    }
                    awaitPendingRead();
                    return 42;
                },
                BatchOptions.timeout("replicas", REQUEST_TIMEOUT).parallelism(2));

        assertThat(race.winnerValuesOrThrow()).containsExactly(42);
        assertThat(race.results().get(0).cancellationReason().kind()).isEqualTo(CancellationReason.Kind.QUORUM_REACHED);
        assertThat(race.executionExitConfirmed()).isTrue();
        assertReadAborted();
    }

    @Test
    void clientReadTimeoutIsAnApplicationFailure() throws Exception {
        startServer();
        TaskKey<Integer> slow = TaskKey.named("slow");
        TaskGroupResult<Void> group = runtime.group("request", REQUEST_TIMEOUT)
                .par(slow, io, () -> fetch(Duration.ofMillis(200)))
                .runAll();

        assertThat(group.resultOf(slow).failureCause().userCodeFailure()).isTrue();
        assertThat(group.termination().failure()).hasCauseInstanceOf(SocketTimeoutException.class);
        assertThat(readFailure.get()).isSameAs(group.termination().failure().getCause());
        assertThat(closedByAbort.getCount()).isEqualTo(1);
    }

    @Test
    void socketTimeoutNeverRoundsDownToAnUnlimitedWait() throws IOException {
        assertThatThrownBy(() -> timeoutMillis(Duration.ZERO)).isInstanceOf(SocketTimeoutException.class);
        assertThatThrownBy(() -> timeoutMillis(Duration.ofNanos(999_999))).isInstanceOf(SocketTimeoutException.class);
        assertThat(timeoutMillis(Duration.ofNanos(1_999_999))).isEqualTo(1);
        assertThat(timeoutMillis(Duration.ofNanos(Long.MAX_VALUE))).isEqualTo(CLIENT_LIMIT.toMillis());
    }

    private static int timeoutMillis(Duration remaining) throws SocketTimeoutException {
        Checkpoints.checkpoint();
        if (remaining.compareTo(Duration.ofMillis(1)) < 0) {
            throw new SocketTimeoutException("less than one millisecond left");
        }
        return (int) (remaining.compareTo(CLIENT_LIMIT) < 0 ? remaining : CLIENT_LIMIT).toMillis();
    }

    private int fetch(Duration bodyLimit) {
        try (Socket socket = new Socket();
                Checkpoints.Registration abort = Checkpoints.onCancellation(() -> {
                    socket.close();
                    closedByAbort.countDown();
                })) {
            socket.connect(
                    server.getAddress(), timeoutMillis(Checkpoints.remaining().orElse(CLIENT_LIMIT)));
            socket.getOutputStream().write("GET / HTTP/1.0\r\n\r\n".getBytes(US_ASCII));
            socket.setSoTimeout(timeoutMillis(Checkpoints.remaining().orElse(CLIENT_LIMIT)));
            assertThat(socket.getSoTimeout()).isBetween(1, (int) REQUEST_TIMEOUT.toMillis());

            BufferedReader response = new BufferedReader(new InputStreamReader(socket.getInputStream(), US_ASCII));
            String header;
            do {
                header = response.readLine();
            } while (header != null && !header.isEmpty());
            assertThat(response.read()).isEqualTo((int) 'a');
            // Only shorten the timeout once the first byte has arrived. Setup time is independent.
            int remaining = timeoutMillis(Checkpoints.remaining().orElse(CLIENT_LIMIT));
            socket.setSoTimeout(Math.min(remaining, timeoutMillis(bodyLimit)));
            bodyReader.set(Thread.currentThread());
            try {
                return response.read();
            } catch (IOException failure) {
                readFailure.set(failure);
                throw failure;
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                exchange.sendResponseHeaders(200, 2);
                exchange.getResponseBody().write('a');
                exchange.getResponseBody().flush();
                // Withhold the second byte until the caller has checked the abort.
                Checkpoints.checkAwait(releaseServer, 20, SECONDS);
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    private void awaitPendingRead() {
        // Publishing the reader alone would allow cancellation before the second read starts.
        // Observe entry through a public Java frame, independent of the VM's socket implementation.
        long deadline = System.nanoTime() + SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Thread reader = bodyReader.get();
            if (reader != null
                    && Arrays.stream(reader.getStackTrace())
                            .anyMatch(frame -> frame.getClassName().equals(InputStreamReader.class.getName())
                                    && frame.getMethodName().equals("read"))) {
                return;
            }
            Checkpoints.checkSleep(1, MILLISECONDS);
        }
        throw new AssertionError("no pending HTTP body read observed");
    }

    private void assertReadAborted() throws InterruptedException {
        assertThat(closedByAbort.await(5, SECONDS)).isTrue();
        assertThat(readFailure.get()).isInstanceOf(SocketException.class);
    }
}
