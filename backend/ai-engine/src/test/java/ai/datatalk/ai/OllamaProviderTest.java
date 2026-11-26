package ai.datatalk.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class OllamaProviderTest {
    @Test
    void streamsGenerateProtocolAndDiscardsThinking() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        var request = new AtomicReference<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/generate", exchange -> {
            try (exchange) {
                request.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.getResponseHeaders().set("Content-Type", "application/x-ndjson");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write("""
                    {"thinking":"internal trace","response":"","done":false}
                    {"response":"30","done":false}
                    {"response":" customers","done":false}
                    {"response":"","done":true,"prompt_eval_count":12,"eval_count":2}
                    """.getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        try {
            OllamaProvider provider = new OllamaProvider(mapper, "http://127.0.0.1:" + server.getAddress().getPort(),
                "gemma4:26b", 5, 8192, 100, 0.1, "");
            var deltas = new ArrayList<String>();
            var prompt = new Prompt(List.of(new SystemMessage("Use the supplied data"), new UserMessage("Count customers")));
            var output = provider.generate(prompt, provider.defaultModel(), mapper.readTree("\"json\""), deltas::add);
            assertEquals("30 customers", output.text());
            assertEquals(12, output.promptTokens());
            assertEquals(2, output.completionTokens());
            assertEquals(List.of("30", " customers"), deltas);
            var sent = mapper.readTree(request.get());
            assertEquals("gemma4:26b", sent.path("model").asText());
            assertEquals("Count customers", sent.path("prompt").asText());
            assertEquals("Use the supplied data", sent.path("system").asText());
            assertEquals("json", sent.path("format").asText());
            assertTrue(sent.path("stream").asBoolean());
            assertFalse(sent.path("think").asBoolean(true));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void timesOutWhenTheResponseBodyStallsAfterHeaders() throws Exception {
        var unblock = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/generate", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(
                    "{\"response\":\"partial\",\"done\":false}\n".getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
                unblock.await(8, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try {
            var provider = new OllamaProvider(new ObjectMapper(), "http://127.0.0.1:" + server.getAddress().getPort(),
                "gemma4:26b", 2, 8192, 100, 0.1, "");
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                var partial = new ArrayList<String>();
                var failure = assertThrows(AnalyticsException.class, () ->
                    provider.generate(new Prompt("Count orders"), provider.defaultModel(), null, partial::add));
                assertEquals("MODEL_TIMEOUT", failure.code());
                assertEquals(List.of("partial"), partial);
            });
        } finally {
            unblock.countDown();
            server.stop(0);
        }
    }

    @Test
    void sendsApiKeyAndRetriesOnceWhenTheServerIsTemporarilyUnavailable() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var authorization = new AtomicReference<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/generate", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                if (calls.incrementAndGet() == 1) {
                    byte[] busy = "{\"error\":\"loading model\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(503, busy.length);
                    exchange.getResponseBody().write(busy);
                    return;
                }
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write("{\"response\":\"ready\",\"done\":true}\n".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        try {
            var provider = new OllamaProvider(new ObjectMapper(), "http://127.0.0.1:" + server.getAddress().getPort(),
                "gemma4:26b", 10, 8192, 100, 0.1, "secret-key");
            var output = provider.generate(new Prompt("Say ready"), provider.defaultModel(), null, ignored -> {});
            assertEquals("ready", output.text());
            assertEquals(2, calls.get());
            assertEquals("Bearer secret-key", authorization.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void reportsRejectedCredentialsAndMissingModelsDistinctly() throws Exception {
        var status = new java.util.concurrent.atomic.AtomicInteger(401);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/generate", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] body = "{\"error\":\"model 'missing' not found, try pulling it first\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status.get(), body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var provider = new OllamaProvider(new ObjectMapper(), "http://127.0.0.1:" + server.getAddress().getPort(),
                "missing", 5, 8192, 100, 0.1, "");
            var rejected = assertThrows(AnalyticsException.class, () ->
                provider.generate(new Prompt("Hi"), "missing", null, ignored -> {}));
            assertEquals("OLLAMA_UNAUTHORIZED", rejected.code());
            status.set(404);
            var missing = assertThrows(AnalyticsException.class, () ->
                provider.generate(new Prompt("Hi"), "missing", null, ignored -> {}));
            assertEquals("MODEL_NOT_FOUND", missing.code());
            assertTrue(missing.getMessage().contains("missing"));
        } finally {
            server.stop(0);
        }
    }
}
