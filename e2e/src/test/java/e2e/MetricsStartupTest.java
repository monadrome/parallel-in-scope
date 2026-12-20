package e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class MetricsStartupTest {
    @Test
    void failedSecondAllocationReleasesTheDownstreamPort() throws IOException {
        InetSocketAddress loopback = new InetSocketAddress("127.0.0.1", 0);
        HttpServer first = HttpServer.create(loopback, 0);
        InetSocketAddress address = first.getAddress();
        AtomicInteger allocations = new AtomicInteger();
        BindException failure = new BindException("second server unavailable");
        try {
            assertSame(
                    failure,
                    assertThrows(
                            IOException.class,
                            () -> MetricsApplication.start((requested, backlog) -> {
                                assertEquals(loopback, requested);
                                if (allocations.getAndIncrement() == 0) {
                                    return first;
                                }
                                throw failure;
                            })));
            assertEquals(2, allocations.get());
            try (ServerSocket replacement = new ServerSocket()) {
                replacement.bind(address);
            }
        } finally {
            first.stop(0);
        }
    }
}
