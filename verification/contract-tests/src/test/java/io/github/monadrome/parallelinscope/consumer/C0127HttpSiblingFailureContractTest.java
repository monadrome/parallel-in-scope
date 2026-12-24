package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.*;

import io.github.monadrome.parallelinscope.*;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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

@Tag("C-0127")
class C0127HttpSiblingFailureContractTest {
    private final AtomicReference<Thread> reader = new AtomicReference<>();
    private final AtomicInteger aborts = new AtomicInteger();
    private final CountDownLatch abortCompleted = new CountDownLatch(1);
    private final AtomicReference<SocketException> readFailure = new AtomicReference<>();
    private final AtomicBoolean readerExited = new AtomicBoolean();

    @Test
    public void siblingFailureClosesPendingHttpRead() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(2);
        ParId id = ParId.of("http");
        TaskKey<Integer> slow = TaskKey.named("slow");
        TaskKey<String> peer = TaskKey.named("peer");
        IllegalStateException expected = new IllegalStateException("peer failure");

        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                ParRuntime runtime = ParRuntime.builder().register(id, workers).build()) {
            listener.setSoTimeout(5000);
            Par par = runtime.par(id);
            TaskGroupResult<Void> group = runtime.group("http-fail-fast", Duration.ofSeconds(45))
                    .closeGrace(Duration.ofSeconds(10))
                    .par(slow, par, () -> readBody(listener))
                    .par(peer, par, () -> {
                        awaitPendingRead();
                        assertTrue(Checkpoints.remaining().get().compareTo(Duration.ofSeconds(5)) > 0);
                        throw expected;
                    })
                    .runAll();

            assertEquals(ScopeTermination.Kind.FAILED, group.termination().kind());
            assertSame(expected, group.termination().failure());
            assertEquals(
                    FailureCause.Kind.USER_CODE_FAILURE,
                    group.termination().failureCause().kind());
            ImmediateResult<String> failed = group.resultOf(peer);
            assertEquals(TaskTermination.Kind.FAILED, failed.termination().kind());
            assertSame(expected, failed.throwable());

            ImmediateResult<Integer> cancelled = group.resultOf(slow);
            assertEquals(TaskTermination.Kind.CANCELLED, cancelled.termination().kind());
            assertEquals(
                    CancellationReason.Kind.ABORTED_BY_FAIL_FAST,
                    cancelled.cancellationReason().kind());
            assertNull(cancelled.failureCause());
            assertTrue(group.executionExitConfirmed());
            assertTrue(group.unexitedExecutions().isEmpty());
            assertTrue(readerExited.get());
            assertTrue(abortCompleted.await(5, TimeUnit.SECONDS));
            assertEquals(1, aborts.get());
            assertNotNull(readFailure.get(), "The registered socket close must break the second body read");
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private int readBody(ServerSocket listener) throws IOException {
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
                        return body.read();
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
