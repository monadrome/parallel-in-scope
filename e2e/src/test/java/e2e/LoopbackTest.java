package e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

@Isolated("Temporarily replaces the JVM proxy selector and standard output")
class LoopbackTest {
    @Test
    void applicationAndDownstreamBypassHttpProxySelection() throws IOException {
        ProxySelector original = ProxySelector.getDefault();
        PrintStream originalOut = System.out;
        ByteArrayOutputStream transcript = new ByteArrayOutputStream();
        try (PrintStream output = new PrintStream(transcript, true, "UTF-8")) {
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
            System.setOut(output);
            try {
                MetricsApplication.main(new String[] {"/checkout/book/3"});
            } finally {
                System.setOut(originalOut);
            }
        } finally {
            ProxySelector.setDefault(original);
        }
        assertEquals(
                "/checkout/book/3 200\nquantity=3 total=30\n",
                transcript.toString("UTF-8").replace("\r\n", "\n"));
    }
}
