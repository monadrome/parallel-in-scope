package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.*;

import io.github.monadrome.parallelinscope.*;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0128")
class C0128HttpReplicaRaceContractTest {
    private final AtomicReference<Thread> reader = new AtomicReference<>();
    private final AtomicInteger aborts = new AtomicInteger();
    private final CountDownLatch abortCompleted = new CountDownLatch(1);
    private final AtomicReference<SocketException> readFailure = new AtomicReference<>();
    private final AtomicBoolean readerExited = new AtomicBoolean();

    @Test
    public void firstReplicaSuccessClosesPendingHttpRead() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(2);
        ParId id = ParId.of("replicas");

        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                ParRuntime runtime = ParRuntime.builder().register(id, workers).build()) {
            listener.setSoTimeout(5000);
            BatchRaceResult<String> race = runtime.par(id)
                    .raceK(
                            1,
                            Arrays.asList("slow", "fast"),
                            candidate -> {
                                if ("slow".equals(candidate)) {
                                    try {
                                        return readBody(listener);
                                    } catch (IOException failure) {
                                        throw new UncheckedIOException(failure);
                                    }
                                }
                                awaitPendingRead();
                                assertTrue(Checkpoints.remaining().get().compareTo(Duration.ofSeconds(5)) > 0);
                                return "fast-response";
                            },
                            BatchOptions.timeout("http-race", Duration.ofSeconds(45))
                                    .parallelism(2)
                                    .closeGrace(Duration.ofSeconds(10)));

            assertEquals(ScopeTermination.Kind.SUCCESS, race.termination().kind());
            assertEquals(Collections.singletonList(1), race.winnerIndices());
            assertEquals(Collections.singletonList("fast-response"), race.winnerValuesOrThrow());
            assertEquals(2, race.results().size());

            ImmediateResult<String> slow = race.results().get(0);
            assertEquals(TaskTermination.Kind.CANCELLED, slow.termination().kind());
            assertEquals(
                    CancellationReason.Kind.QUORUM_REACHED,
                    slow.cancellationReason().kind());
            assertNull(slow.failureCause());

            ImmediateResult<String> fast = race.results().get(1);
            assertEquals(TaskTermination.Kind.SUCCESS, fast.termination().kind());
            assertEquals("fast-response", fast.valueOrThrow());
            assertTrue(race.executionExitConfirmed());
            assertTrue(race.unexitedExecutions().isEmpty());
            assertTrue(readerExited.get());
            assertTrue(abortCompleted.await(5, TimeUnit.SECONDS));
            assertEquals(1, aborts.get());
            assertNotNull(readFailure.get(), "The registered socket close must break the second body read");
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private String readBody(ServerSocket listener) throws IOException {
        try (Socket client = new Socket();
                Checkpoints.Registration registration = Checkpoints.onCancellation(() -> {
                    aborts.incrementAndGet();
                    client.close();
                    abortCompleted.countDown();
                })) {
            client.connect(listener.getLocalSocketAddress(), 5000);
            client.setSoTimeout(20000);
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

                DataInputStream input = new DataInputStream(client.getInputStream());
                byte[] actualHeaders = new byte[headers.length];
                input.readFully(actualHeaders);
                assertArrayEquals(headers, actualHeaders);
                assertEquals((int) 'A', input.read());

                try (InputStreamReader body = new InputStreamReader(input, StandardCharsets.US_ASCII)) {
                    reader.set(Thread.currentThread());
                    try {
                        return "slow-response-" + body.read();
                    } catch (SocketException failure) {
                        if (aborts.get() == 1) {
                            readFailure.set(failure);
                        }
                        throw failure;
                    } finally {
                        reader.set(null);
                    }
                }
            }
        } finally {
            readerExited.set(true);
        }
    }

    private void awaitPendingRead() {
        long start = System.nanoTime();
        long limit = TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() - start < limit) {
            Thread thread = reader.get();
            if (thread != null) {
                for (StackTraceElement frame : thread.getStackTrace()) {
                    if (InputStreamReader.class.getName().equals(frame.getClassName())
                            && "read".equals(frame.getMethodName())
                            && reader.get() == thread) {
                        return;
                    }
                }
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        fail("No InputStreamReader.read frame observed for the withheld byte");
    }
}
