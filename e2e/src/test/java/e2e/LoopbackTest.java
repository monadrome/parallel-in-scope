package e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

@Isolated("Temporarily replaces the JVM proxy selector")
class LoopbackTest {
    @Test
    void applicationAndDownstreamBypassHttpProxySelection() throws IOException {
        ProxySelector original = ProxySelector.getDefault();
        try (MetricsApplication app = MetricsApplication.start()) {
            ProxySelector.setDefault(new ProxySelector() {
                @Override
                public List<Proxy> select(URI uri) {
                    // Java 8 also asks about socket-level SOCKS routing, which never sees the HTTP path.
                    if ("socket".equals(uri.getScheme())) {
                        return Collections.singletonList(Proxy.NO_PROXY);
                    }
                    throw new AssertionError("loopback request exposed to proxy selector: " + uri);
                }

                @Override
                public void connectFailed(URI uri, SocketAddress address, IOException failure) {
                    throw new AssertionError(failure);
                }
            });
            Response response = Response.get(app.endpoint().resolve("/checkout/book/3"), 20000);
            assertEquals(200, response.status);
            assertEquals("quantity=3 total=30", response.body);
        } finally {
            ProxySelector.setDefault(original);
        }
    }
}
