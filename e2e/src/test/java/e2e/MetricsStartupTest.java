package e2e;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class MetricsStartupTest {
    @Test
    void failedSecondAllocationReleasesTheDownstreamPort() throws IOException {
        HttpServer first = HttpServer.create();
        AtomicReference<InetSocketAddress> address = new AtomicReference<>();
        IOException failure = new IOException("second server unavailable");
        try {
            assertSame(
                    failure,
                    assertThrows(
                            IOException.class,
                            () -> MetricsApplication.start(() -> {
                                if (first.getAddress() == null) {
                                    return first;
                                }
                                address.set(first.getAddress());
                                throw failure;
                            })));
            assertNotNull(address.get());
            try (ServerSocket replacement = new ServerSocket()) {
                replacement.bind(address.get());
            }
        } finally {
            first.stop(0);
        }
    }
}
