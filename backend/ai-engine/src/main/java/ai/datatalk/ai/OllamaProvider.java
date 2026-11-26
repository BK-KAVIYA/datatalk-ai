package ai.datatalk.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

@Component
public class OllamaProvider implements ModelProvider {
    private static final Logger log = LoggerFactory.getLogger(OllamaProvider.class);
    private static final int MAX_RESPONSE_CHARS = 128_000;
    private static final int MAX_ERROR_BYTES = 2048;
    private static final Duration DISCOVERY_TIMEOUT = Duration.ofSeconds(6);
    private static final int MAX_ATTEMPTS = 2;
    private static final Duration RETRY_DELAY = Duration.ofMillis(750);
    /** Gateway and overload statuses that a proxy in front of Ollama returns while it restarts or loads a model. */
    private static final Set<Integer> TRANSIENT_STATUSES = Set.of(429, 502, 503, 504);

    private final String authorization;
    private final String generateUrl;
    private final String tagsUrl;
    private final String baseUrl;
    private final ObjectMapper mapper;
    private final HttpClient client;
    private final String defaultModel;
    private final Duration timeout;
    private final int contextWindow;
    private final int maxTokens;
    private final double temperature;

    public OllamaProvider(ObjectMapper mapper,
                          @Value("${OLLAMA_BASE_URL:https://ollama.tools-treinetic.xyz}") String baseUrl,
                          @Value("${OLLAMA_MODEL:gemma4:26b}") String defaultModel,
                          @Value("${OLLAMA_TIMEOUT_SECONDS:120}") long timeoutSeconds,
                          @Value("${OLLAMA_CONTEXT_TOKENS:8192}") int contextWindow,
                          @Value("${OLLAMA_MAX_OUTPUT_TOKENS:1800}") int maxTokens,
                          @Value("${OLLAMA_TEMPERATURE:0.1}") double temperature,
                          @Value("${OLLAMA_API_KEY:}") String apiKey) {
        this.authorization = apiKey == null || apiKey.isBlank() ? null : "Bearer " + apiKey.strip();
        URI base = URI.create(baseUrl.strip().replaceAll("/+$", ""));
        if (base.getHost() == null || !List.of("http", "https").contains(base.getScheme())
            || base.getUserInfo() != null || base.getQuery() != null || base.getFragment() != null) {
            throw new IllegalArgumentException("OLLAMA_BASE_URL must be a server URL");
        }
        this.generateUrl = base + "/api/generate";
        this.tagsUrl = base + "/api/tags";
        this.baseUrl = base.toString();
        this.mapper = mapper;
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();
        this.defaultModel = defaultModel;
        this.timeout = Duration.ofSeconds(timeoutSeconds);
        this.contextWindow = contextWindow;
        this.maxTokens = maxTokens;
        this.temperature = temperature;
    }

    @Override
    public String defaultModel() {
        return defaultModel;
    }

    public String baseUrl() {
        return baseUrl;
    }

    public boolean probe(String model) {
        return !generate(new Prompt("Reply with one word: ready."), model, null, ignored -> {}).text().isBlank();
    }

    @Override
    public List<String> availableModels() {
        long start = System.nanoTime();
        try {
            HttpRequest request = request(tagsUrl).timeout(DISCOVERY_TIMEOUT).GET().build();
            HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                if (response.statusCode() != 200) {
                    throw failure(response.statusCode(), errorDetail(body), null);
                }
                byte[] payload = readWithinDeadline(body, remainingNanos(DISCOVERY_TIMEOUT, start),
                    () -> body.readNBytes(MAX_RESPONSE_CHARS + 1));
                if (payload.length > MAX_RESPONSE_CHARS) {
                    throw offline();
                }
                JsonNode document = mapper.readTree(payload);
                if (document == null || !document.path("models").isArray()) {
                    throw offline();
                }
                Set<String> names = new LinkedHashSet<>();
                names.add(defaultModel);
                document.path("models").forEach(item -> {
                    String name = item.path("name").asText();
                    if (name.length() <= 150 && !name.isBlank()) {
                        names.add(name);
                    }
                });
                return names.stream().limit(100).toList();
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Model discovery cancelled");
        } catch (IOException exception) {
            log.warn("Ollama model discovery failed url={} type={}", tagsUrl, exception.getClass().getSimpleName());
            throw offline();
        }
    }

    @Override
    public Completion generate(Prompt prompt, String model, JsonNode format, Consumer<String> delta) {
        long start = System.nanoTime();
        ObjectNode payload = mapper.createObjectNode();
        payload.put("model", model);
        payload.put("prompt", prompt.getInstructions().stream()
            .filter(message -> message.getMessageType() != MessageType.SYSTEM)
            .map(message -> message.getText()).reduce((first, next) -> first + "\n\n" + next).orElse(""));
        String system = prompt.getInstructions().stream().filter(message -> message.getMessageType() == MessageType.SYSTEM)
            .map(message -> message.getText()).findFirst().orElse("");
        payload.put("system", system);
        payload.put("stream", true);
        payload.put("think", false);
        if (format != null) {
            payload.set("format", format);
        }
        payload.putObject("options").put("temperature", temperature)
            .put("num_ctx", contextWindow).put("num_predict", maxTokens);

        String body = payload.toString();
        // Retries happen only before any response body is read, so streamed tokens are never repeated.
        for (int attempt = 1; ; attempt++) {
            long remaining = remainingNanos(timeout, start);
            if (remaining <= 0) {
                throw timeout();
            }
            HttpRequest request = request(generateUrl).timeout(Duration.ofNanos(remaining))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            try {
                HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
                try (InputStream stream = response.body()) {
                    int status = response.statusCode();
                    if (status != 200) {
                        String detail = errorDetail(stream);
                        if (TRANSIENT_STATUSES.contains(status) && canRetry(attempt, start)) {
                            log.warn("Ollama returned status={} model={} attempt={}; retrying detail={}", status, model, attempt, detail);
                            pause();
                            continue;
                        }
                        throw failure(status, detail, model);
                    }
                    return readWithinDeadline(stream, remainingNanos(timeout, start), () -> readCompletion(stream, delta));
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new CancellationException("Model request cancelled");
            } catch (java.net.http.HttpConnectTimeoutException | java.net.ConnectException exception) {
                if (canRetry(attempt, start)) {
                    log.warn("Could not reach Ollama url={} model={} attempt={}; retrying", baseUrl, model, attempt);
                    pauseOrCancel();
                    continue;
                }
                log.warn("Could not reach Ollama url={} model={} type={}", baseUrl, model, exception.getClass().getSimpleName());
                throw offline();
            } catch (java.net.http.HttpTimeoutException exception) {
                throw timeout();
            } catch (IOException exception) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new CancellationException("Model request cancelled");
                }
                log.warn("Ollama request failed url={} model={} type={}", baseUrl, model, exception.getClass().getSimpleName());
                throw offline();
            }
        }
    }

    private HttpRequest.Builder request(String url) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url));
        return authorization == null ? builder : builder.header("Authorization", authorization);
    }

    private boolean canRetry(int attempt, long start) {
        return attempt < MAX_ATTEMPTS && remainingNanos(timeout, start) > RETRY_DELAY.toNanos() * 2;
    }

    private static void pause() throws InterruptedException {
        Thread.sleep(RETRY_DELAY);
    }

    private static void pauseOrCancel() {
        try {
            pause();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Model request cancelled");
        }
    }

    /** Reads Ollama's {"error": "..."} body, bounded and on one line, for logs and error classification. */
    private String errorDetail(InputStream body) {
        try {
            byte[] bytes = body.readNBytes(MAX_ERROR_BYTES);
            String text = new String(bytes, StandardCharsets.UTF_8);
            try {
                JsonNode document = mapper.readTree(text);
                if (document != null && document.path("error").isTextual()) {
                    text = document.path("error").asText();
                }
            } catch (com.fasterxml.jackson.core.JsonProcessingException notJson) {
                // A proxy in front of Ollama may answer with HTML or plain text.
            }
            return text.replaceAll("\\s+", " ").strip();
        } catch (IOException unreadable) {
            return "";
        }
    }

    private AnalyticsException failure(int status, String detail, String model) {
        log.warn("Ollama request failed url={} status={} model={} detail={}", baseUrl, status, model, detail);
        if (status == 401 || status == 403) {
            return new AnalyticsException("OLLAMA_UNAUTHORIZED",
                "The Ollama server rejected the request. Check OLLAMA_API_KEY.");
        }
        if (status == 404 && model != null && detail.toLowerCase(java.util.Locale.ROOT).contains("model")) {
            return new AnalyticsException("MODEL_NOT_FOUND",
                "The model '" + model + "' is not available on the Ollama server. Pull it there or change OLLAMA_MODEL.");
        }
        if (status == 404) {
            return new AnalyticsException("OLLAMA_UNAVAILABLE",
                "The Ollama API was not found. Check that OLLAMA_BASE_URL is the server address without /api.");
        }
        return offline();
    }

    private static long remainingNanos(Duration limit, long start) {
        return limit.toNanos() - (System.nanoTime() - start);
    }

    private static <T> T readWithinDeadline(InputStream body, long remainingNanos, BodyReader<T> read) throws IOException {
        if (remainingNanos <= 0) {
            throw timeout();
        }
        AtomicBoolean expired = new AtomicBoolean();
        var deadline = Deadlines.TIMER.schedule(() -> {
            expired.set(true);
            try {
                body.close();
            } catch (IOException ignored) {
                // The reader owns the same stream and may have closed it already.
            }
        }, remainingNanos, TimeUnit.NANOSECONDS);
        try {
            T result = read.read();
            if (expired.get()) {
                throw timeout();
            }
            return result;
        } catch (IOException | AnalyticsException exception) {
            if (expired.get()) {
                throw timeout();
            }
            throw exception;
        } finally {
            deadline.cancel(false);
        }
    }

    private Completion readCompletion(InputStream body, Consumer<String> delta) throws IOException {
        try (var reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            StringBuilder text = new StringBuilder();
            for (String line; (line = readBoundedLine(reader)) != null;) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new CancellationException("Model request cancelled");
                }
                if (line.isBlank()) {
                    continue;
                }
                JsonNode part;
                try {
                    part = mapper.readTree(line);
                } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
                    throw invalidOutput();
                }
                if (!part.isObject()) {
                    throw invalidOutput();
                }
                if (part.has("error")) {
                    log.warn("Ollama reported an error while generating url={} detail={}", baseUrl,
                        part.path("error").asText().replaceAll("\\s+", " "));
                    throw offline();
                }
                String token = part.path("response").asText("");
                text.append(token);
                if (text.length() > MAX_RESPONSE_CHARS) {
                    throw invalidOutput();
                }
                if (!token.isEmpty()) {
                    delta.accept(token);
                }
                if (part.path("done").asBoolean()) {
                    if (part.path("done_reason").asText().equals("length")) {
                        throw invalidOutput();
                    }
                    return new Completion(text.toString(), Math.max(0, part.path("prompt_eval_count").asInt()),
                        Math.max(0, part.path("eval_count").asInt()));
                }
            }
        }
        throw invalidOutput();
    }

    @FunctionalInterface
    private interface BodyReader<T> {
        T read() throws IOException;
    }

    private static String readBoundedLine(BufferedReader reader) throws IOException {
        StringBuilder line = new StringBuilder();
        for (int character; (character = reader.read()) != -1;) {
            if (character == '\n') {
                return line.toString();
            }
            if (line.length() == MAX_RESPONSE_CHARS) {
                throw invalidOutput();
            }
            line.append((char) character);
        }
        return line.isEmpty() ? null : line.toString();
    }

    private static final class Deadlines {
        private static final java.util.concurrent.ScheduledThreadPoolExecutor TIMER =
            new java.util.concurrent.ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon()
                .name("ollama-deadline-", 0).factory());
        static {
            TIMER.setRemoveOnCancelPolicy(true);
        }
    }

    private static AnalyticsException invalidOutput() {
        return new AnalyticsException("INVALID_MODEL_RESPONSE", "Ollama returned an incomplete or invalid response.");
    }

    private static AnalyticsException offline() {
        return new AnalyticsException("OLLAMA_UNAVAILABLE", "The Ollama server could not complete the request.");
    }

    private static AnalyticsException timeout() {
        return new AnalyticsException("MODEL_TIMEOUT", "Ollama took too long to respond.");
    }
}
