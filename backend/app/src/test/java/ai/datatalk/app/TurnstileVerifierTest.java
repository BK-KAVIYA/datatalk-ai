package ai.datatalk.app;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TurnstileVerifierTest {
    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    private TurnstileVerifier stub(int status, String body, long delayMillis, AtomicReference<String> received) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/verify", exchange -> {
            if (received != null) {
                received.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            }
            try {
                Thread.sleep(delayMillis);
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch (Exception ignored) {
                // client gave up
            } finally {
                exchange.close();
            }
        });
        server.start();
        return new TurnstileVerifier("http://127.0.0.1:" + server.getAddress().getPort() + "/verify", "test-secret");
    }

    @Test
    void successTrue() throws Exception {
        var received = new AtomicReference<String>();
        assertThat(stub(200, "{\"success\":true}", 0, received).verify("tok en", "203.0.113.5")).isTrue();
        assertThat(received.get()).contains("secret=test-secret", "response=tok+en", "remoteip=203.0.113.5");
    }

    @Test
    void successFalse() throws Exception {
        assertThat(stub(200, "{\"success\":false,\"error-codes\":[\"invalid-input-response\"]}", 0, null)
            .verify("bad", "203.0.113.5")).isFalse();
    }

    @Test
    void serverErrorIsFalse() throws Exception {
        assertThat(stub(500, "{\"success\":true}", 0, null).verify("tok", "203.0.113.5")).isFalse();
    }

    @Test
    void timeoutIsFalse() throws Exception {
        assertThat(stub(200, "{\"success\":true}", 7000, null).verify("tok", "203.0.113.5")).isFalse();
    }

    @Test
    void blankTokenIsFalseWithoutCall() throws Exception {
        assertThat(stub(200, "{\"success\":true}", 0, null).verify(" ", "203.0.113.5")).isFalse();
    }
}
