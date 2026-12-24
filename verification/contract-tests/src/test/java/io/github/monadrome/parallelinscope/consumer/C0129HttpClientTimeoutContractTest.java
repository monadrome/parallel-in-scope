package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.*;

import io.github.monadrome.parallelinscope.*;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0129")
class C0129HttpClientTimeoutContractTest {
    private final AtomicInteger aborts = new AtomicInteger();
    private final AtomicReference<SocketTimeoutException> bodyTimeout = new AtomicReference<>();
    private final AtomicReference<Duration> remainingAtTimeout = new AtomicReference<>();
    private final AtomicBoolean clientClosed = new AtomicBoolean();

    @Test
    public void clientTimeoutRemainsUserCodeFailure() throws Exception {
        assertThrows(SocketTimeoutException.class, () -> timeoutMillis(300, Duration.ofNanos(999999)));
        assertThrows(SocketTimeoutException.class, () -> timeoutMillis(300, Duration.ZERO));
        assertEquals(1, timeoutMillis(300, Duration.ofMillis(1)));
        assertEquals(17, timeoutMillis(300, Duration.ofMillis(17)));
        assertEquals(300, timeoutMillis(300, Duration.ofSeconds(10)));

        ExecutorService workers = Executors.newSingleThreadExecutor();
        ParId id = ParId.of("http-client");
        TaskKey<Integer> key = TaskKey.named("reader");

        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                ParRuntime runtime = ParRuntime.builder().register(id, workers).build()) {
            listener.setSoTimeout(5000);
            TaskGroupResult<Void> group = runtime.group("http-client-timeout", Duration.ofSeconds(30))
                    .closeGrace(Duration.ofSeconds(10))
                    .par(key, runtime.par(id), () -> readBody(listener))
                    .runAll();

            SocketTimeoutException expected = bodyTimeout.get();
            assertNotNull(expected, "The outstanding body read must time out");
            assertNotNull(remainingAtTimeout.get());
            assertTrue(remainingAtTimeout.get().compareTo(Duration.ofSeconds(5)) > 0);
            assertEquals(ScopeTermination.Kind.FAILED, group.termination().kind());
            assertEquals(
                    FailureCause.Kind.USER_CODE_FAILURE,
                    group.termination().failureCause().kind());
            assertSame(expected, group.termination().failure());
            assertNull(group.termination().cancellationReason());

            ImmediateResult<Integer> result = group.resultOf(key);
            assertEquals(TaskTermination.Kind.FAILED, result.termination().kind());
            assertEquals(
                    FailureCause.Kind.USER_CODE_FAILURE, result.failureCause().kind());
            assertSame(expected, result.failureCause().cause());
            assertSame(expected, result.throwable());
            assertNull(result.cancellationReason());
            assertEquals(0, aborts.get());
            assertTrue(clientClosed.get());
            assertTrue(group.executionExitConfirmed());
            assertTrue(group.unexitedExecutions().isEmpty());
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private int readBody(ServerSocket listener) throws IOException {
        Socket socket = new Socket();
        try (Socket client = socket;
                Checkpoints.Registration registration = Checkpoints.onCancellation(() -> {
                    aborts.incrementAndGet();
                    client.close();
                })) {
            client.connect(
                    listener.getLocalSocketAddress(),
                    timeoutMillis(5000, Checkpoints.remaining().get()));
            try (Socket server = listener.accept()) {
                server.setSoTimeout(5000);
                byte[] request = "GET / HTTP/1.0\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
                client.getOutputStream().write(request);
                client.getOutputStream().flush();
                byte[] received = new byte[request.length];
                new DataInputStream(server.getInputStream()).readFully(received);
                assertArrayEquals(request, received);

                byte[] headers = "HTTP/1.0 200 OK\r\nContent-Length: 2\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
                server.getOutputStream().write(headers);
                server.getOutputStream().write('A');
                server.getOutputStream().flush();

                client.setSoTimeout(timeoutMillis(5000, Checkpoints.remaining().get()));
                DataInputStream input = new DataInputStream(client.getInputStream());
                byte[] actualHeaders = new byte[headers.length];
                input.readFully(actualHeaders);
                assertArrayEquals(headers, actualHeaders);
                assertEquals((int) 'A', input.read());

                client.setSoTimeout(timeoutMillis(300, Checkpoints.remaining().get()));
                try (InputStreamReader body = new InputStreamReader(input, StandardCharsets.US_ASCII)) {
                    try {
                        return body.read();
                    } catch (SocketTimeoutException failure) {
                        bodyTimeout.set(failure);
                        remainingAtTimeout.set(Checkpoints.remaining().get());
                        assertFalse(client.isClosed());
                        assertEquals(0, aborts.get());
                        throw failure;
                    }
                }
            }
        } finally {
            clientClosed.set(socket.isClosed());
        }
    }

    private static int timeoutMillis(int clientLimit, Duration remaining) throws SocketTimeoutException {
        long millis = Math.min((long) clientLimit, remaining.toMillis());
        if (millis < 1) {
            throw new SocketTimeoutException("Insufficient budget for socket wait");
        }
        return (int) millis;
    }
}
