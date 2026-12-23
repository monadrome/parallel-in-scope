package e2e;

import com.google.common.io.ByteStreams;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;

final class Response {
    final int status;
    final String body;

    Response(int status, String body) {
        this.status = status;
        this.body = body;
    }

    static Response get(URI uri, int timeoutMillis) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection(Proxy.NO_PROXY);
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(timeoutMillis);
            connection.setReadTimeout(timeoutMillis);
            int status = connection.getResponseCode();
            try (InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream()) {
                return new Response(
                        status,
                        stream == null ? "" : new String(ByteStreams.toByteArray(stream), StandardCharsets.UTF_8));
            }
        } finally {
            connection.disconnect();
        }
    }
}
