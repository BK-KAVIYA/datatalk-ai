package ai.datatalk.app;

import ai.datatalk.ai.ModelProvider;
import ai.datatalk.ai.OllamaProvider;
import ai.datatalk.shared.Schema;
import java.util.List;
import java.util.function.Function;
import static org.mockito.ArgumentMatchers.eq;
import ai.datatalk.mcp.DatabaseMcpClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PublicModeIntegrationTest {
    private static final String SETUP_TOKEN = randomSecret();
    private static final String ADMIN_PASSWORD = "platform-admin-password";

    @Container
    static final MongoDBContainer metadata = new MongoDBContainer("mongo:8.0");

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry properties) {
        properties.add("spring.data.mongodb.uri", () -> metadata.getReplicaSetUrl("datatalk_public_test"));
        properties.add("INITIAL_ADMIN_SETUP_TOKEN", () -> SETUP_TOKEN);
        properties.add("JWT_SECRET", PublicModeIntegrationTest::randomSecret);
        properties.add("CREDENTIAL_ENCRYPTION_KEY", PublicModeIntegrationTest::randomSecret);
        properties.add("PUBLIC_SIGNUP_ENABLED", () -> "true");
        properties.add("TURNSTILE_SITE_KEY", () -> "site-key-for-tests");
        properties.add("TURNSTILE_SECRET_KEY", () -> "secret-key-for-tests");
        properties.add("QUOTA_DAILY_QUESTIONS", () -> "2");
    }

    @LocalServerPort
    int port;
    @Autowired
    ObjectMapper mapper;
    @MockitoBean
    DatabaseMcpClient mcp;
    @MockitoBean
    OllamaProvider ollama;
    @MockitoBean
    TurnstileVerifier turnstile;
    @Autowired
    MongoTemplate mongo;

    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Test
    void optionsReportPublicMode() throws Exception {
        var response = send("GET", "/auth/options", null, null);
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode body = mapper.readTree(response.body());
        assertThat(body.path("publicSignup").asBoolean()).isTrue();
        assertThat(body.path("emailSignup").asBoolean()).isTrue();
        assertThat(body.path("providers").isArray()).isTrue();
        assertThat(body.path("providers")).isEmpty();
        assertThat(body.path("turnstileSiteKey").asText()).isEqualTo("site-key-for-tests");
    }

    @Test
    void rateLimitUsesForwardedClientIp() throws Exception {
        String login = "{\"email\":\"nobody@example.test\",\"password\":\"wrong-password\"}";
        for (int i = 0; i < 30; i++) {
            assertThat(send("POST", "/auth/login", login, "203.0.113.9").statusCode()).isNotEqualTo(429);
        }
        assertThat(send("POST", "/auth/login", login, "203.0.113.9").statusCode()).isEqualTo(429);
        assertThat(send("POST", "/auth/login", login, "203.0.113.10").statusCode()).isNotEqualTo(429);
    }

    @Test
    void signupCreatesIsolatedWorkspace() throws Exception {
        when(turnstile.verify(any(), any())).thenReturn(true);
        var a = signup("iso-a@example.test", ip());
        var b = signup("iso-b@example.test", ip());
        assertThat(a.statusCode()).isEqualTo(201);
        assertThat(b.statusCode()).isEqualTo(201);
        JsonNode userA = mapper.readTree(a.body()).path("user");
        JsonNode userB = mapper.readTree(b.body()).path("user");
        assertThat(userA.path("workspaceId").asText()).startsWith("ws_").isNotEqualTo(userB.path("workspaceId").asText());
        assertThat(userA.path("role").asText()).isEqualTo("ADMIN");
        assertThat(userB.path("role").asText()).isEqualTo("ADMIN");
        assertThat(userA.path("platformAdmin").asBoolean()).isFalse();
        assertThat(a.headers().allValues("Set-Cookie")).anyMatch(c -> c.startsWith("datatalk_refresh="));
        String tokenA = mapper.readTree(a.body()).path("accessToken").asText();
        String tokenB = mapper.readTree(b.body()).path("accessToken").asText();

        var connection = authed("POST", "/connections", "{\"name\":\"A db\",\"type\":\"MYSQL\",\"host\":\"fixture.invalid\","
            + "\"database\":\"sales\",\"username\":\"reader\",\"password\":\"pw\"}", tokenA);
        assertThat(connection.statusCode()).isEqualTo(201);
        String connectionId = mapper.readTree(connection.body()).path("id").asText();
        assertThat(authed("GET", "/connections", null, tokenA).body()).contains(connectionId);
        assertThat(authed("GET", "/connections", null, tokenB).body()).doesNotContain(connectionId);

        var conversation = authed("POST", "/conversations", "{\"title\":\"private chat\"}", tokenA);
        assertThat(conversation.statusCode()).isEqualTo(201);
        String conversationId = mapper.readTree(conversation.body()).path("id").asText();
        assertThat(authed("GET", "/conversations/" + conversationId, null, tokenA).statusCode()).isEqualTo(200);
        assertThat(authed("GET", "/conversations/" + conversationId, null, tokenB).statusCode()).isEqualTo(404);
    }

    @Test
    void signupRejectsBadCaptcha() throws Exception {
        when(turnstile.verify(any(), any())).thenReturn(false);
        var response = signup("captcha@example.test", ip());
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(mapper.readTree(response.body()).path("code").asText()).isEqualTo("CAPTCHA_FAILED");
        assertThat(mongo.getCollection("users").countDocuments(new org.bson.Document("email", "captcha@example.test"))).isZero();
    }

    @Test
    void signupDuplicateEmailIsGenericConflict() throws Exception {
        when(turnstile.verify(any(), any())).thenReturn(true);
        assertThat(signup("Dupe@Example.test", ip()).statusCode()).isEqualTo(201);
        var second = signup("dupe@example.TEST", ip());
        assertThat(second.statusCode()).isEqualTo(409);
        assertThat(mapper.readTree(second.body()).path("code").asText()).isEqualTo("CONFLICT");
    }

    @Test
    void signupRateLimitedPerIp() throws Exception {
        when(turnstile.verify(any(), any())).thenReturn(true);
        String address = ip();
        for (int i = 0; i < 5; i++) {
            assertThat(signup("limit" + i + "-" + SEQUENCE.incrementAndGet() + "@example.test", address).statusCode()).isEqualTo(201);
        }
        var sixth = signup("limit-sixth@example.test", address);
        assertThat(sixth.statusCode()).isEqualTo(429);
        assertThat(mapper.readTree(sixth.body()).path("code").asText()).isEqualTo("RATE_LIMITED");
    }

    @Test
    void signupRejectsShortPasswordAndBlankName() throws Exception {
        when(turnstile.verify(any(), any())).thenReturn(true);
        var weak = send("POST", "/auth/signup", "{\"email\":\"weak@example.test\",\"password\":\"short\","
            + "\"displayName\":\"Weak\",\"captchaToken\":\"ok\"}", ip());
        assertThat(weak.statusCode()).isEqualTo(400);
        assertThat(mapper.readTree(weak.body()).path("code").asText()).isEqualTo("INVALID_PASSWORD");
        var blank = send("POST", "/auth/signup", "{\"email\":\"blank@example.test\",\"password\":\"a-long-enough-password\","
            + "\"displayName\":\"\",\"captchaToken\":\"ok\"}", ip());
        assertThat(blank.statusCode()).isEqualTo(400);
    }

    @Test
    void membersEndpointsRefusedForNonPlatformAdmins() throws Exception {
        when(turnstile.verify(any(), any())).thenReturn(true);
        var signup = signup("member-check@example.test", ip());
        assertThat(signup.statusCode()).isEqualTo(201);
        String token = mapper.readTree(signup.body()).path("accessToken").asText();
        assertThat(authed("GET", "/workspace/users", null, token).statusCode()).isEqualTo(403);
    }

    @Test
    void signInMethodsForEmailAccountWithoutProviders() throws Exception {
        when(turnstile.verify(any(), any())).thenReturn(true);
        String token = mapper.readTree(signup("methods@example.test", ip()).body()).path("accessToken").asText();
        var identities = authed("GET", "/auth/identities", null, token);
        assertThat(identities.statusCode()).isEqualTo(200);
        assertThat(identities.headers().firstValue("Cache-Control")).hasValueSatisfying(v -> assertThat(v).contains("no-store"));
        JsonNode body = mapper.readTree(identities.body());
        assertThat(body.path("hasPassword").asBoolean()).isTrue();
        assertThat(body.path("identities").isArray()).isTrue();
        assertThat(body.path("identities")).isEmpty();
        // No provider is configured here, so linking is not available and there is nothing to unlink.
        var link = authed("POST", "/auth/oauth2/link/google", null, token);
        assertThat(link.statusCode()).isEqualTo(404);
        assertThat(link.headers().allValues("Set-Cookie")).noneMatch(c -> c.startsWith("datatalk_link="));
        assertThat(authed("DELETE", "/auth/identities/google", null, token).statusCode()).isEqualTo(404);
    }

    @Test
    void chatQuotaReturns429AfterLimit() throws Exception {
        when(turnstile.verify(any(), any())).thenReturn(true);
        var signup = signup("quota@example.test", ip());
        String token = mapper.readTree(signup.body()).path("accessToken").asText();
        var setup = chatSetup(token);
        stubAnalytics(setup.connectionId(), false);
        for (int i = 0; i < 2; i++) {
            var ok = chat(token, setup, "How many orders " + i + "?");
            assertThat(ok.statusCode()).isEqualTo(200);
            assertThat(ok.body()).contains("event:result").doesNotContain("event:failure");
        }
        var third = chat(token, setup, "One more?");
        assertThat(third.statusCode()).isEqualTo(429);
        JsonNode body = mapper.readTree(third.body());
        assertThat(body.path("code").asText()).isEqualTo("QUOTA_EXCEEDED");
        assertThat(body.path("message").asText()).isEqualTo("You've used today's 2 questions. The limit resets at 00:00 UTC.");
        JsonNode me = mapper.readTree(authed("GET", "/auth/me", null, token).body());
        assertThat(me.path("usage").path("questionsToday").asInt()).isEqualTo(2);
        assertThat(me.path("usage").path("dailyLimit").asInt()).isEqualTo(2);
        assertThat(me.path("email").asText()).isEqualTo("quota@example.test");
        assertThat(me.path("platformAdmin").asBoolean()).isFalse();
        assertThat(mongo.getCollection("auditLogs").countDocuments(
            new org.bson.Document("operation", "QUOTA_EXCEEDED").append("userId", me.path("id").asText()))).isEqualTo(1);
    }

    @Test
    void failedChatReleasesSlot() throws Exception {
        when(turnstile.verify(any(), any())).thenReturn(true);
        var signup = signup("failing@example.test", ip());
        String token = mapper.readTree(signup.body()).path("accessToken").asText();
        var setup = chatSetup(token);
        stubAnalytics(setup.connectionId(), true);
        var first = chat(token, setup, "This fails?");
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(first.body()).contains("event:failure");
        var second = chat(token, setup, "This fails again?");
        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(second.body()).contains("event:failure").doesNotContain("REQUEST_IN_PROGRESS");
    }

    @Test
    void modelsHideBaseUrlForUsers() throws Exception {
        when(turnstile.verify(any(), any())).thenReturn(true);
        when(ollama.availableModels()).thenReturn(List.of("gemma4:26b"));
        when(ollama.defaultModel()).thenReturn("gemma4:26b");
        when(ollama.baseUrl()).thenReturn("http://ollama.internal:11434");
        String token = mapper.readTree(signup("models@example.test", ip()).body()).path("accessToken").asText();
        var response = authed("GET", "/models", null, token);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("gemma4:26b").doesNotContain("ollama.internal");
        assertThat(mapper.readTree(response.body()).get(0).path("baseUrl").isNull()).isTrue();
    }

    @Test
    void adminListsUsersWithUsage() throws Exception {
        when(turnstile.verify(any(), any())).thenReturn(true);
        String admin = platformAdminToken();
        var signup = signup("usage-list@example.test", ip());
        JsonNode user = mapper.readTree(signup.body()).path("user");
        String id = user.path("id").asText();
        String today = java.time.LocalDate.now(java.time.ZoneOffset.UTC).toString();
        String earlier = java.time.LocalDate.now(java.time.ZoneOffset.UTC).withDayOfMonth(1).toString();
        mongo.getCollection("usage").insertOne(new org.bson.Document("_id", id + ":" + today).append("userId", id)
            .append("workspaceId", user.path("workspaceId").asText()).append("day", today).append("questions", 2));
        if (!earlier.equals(today)) {
            mongo.getCollection("usage").insertOne(new org.bson.Document("_id", id + ":" + earlier).append("userId", id)
                .append("day", earlier).append("questions", 3));
        }
        mongo.getCollection("usage").insertOne(new org.bson.Document("_id", "global:" + today).append("day", today)
            .append("questions", 99));
        var response = authed("GET", "/admin/users?query=USAGE-LIST", null, admin);
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode list = mapper.readTree(response.body());
        assertThat(list).hasSize(1);
        JsonNode row = list.get(0);
        assertThat(row.path("id").asText()).isEqualTo(id);
        assertThat(row.path("email").asText()).isEqualTo("usage-list@example.test");
        assertThat(row.path("providers").isArray()).isTrue();
        assertThat(row.path("enabled").asBoolean()).isTrue();
        assertThat(row.path("questionsToday").asInt()).isEqualTo(2);
        assertThat(row.path("questionsThisMonth").asInt()).isEqualTo(earlier.equals(today) ? 2 : 5);
        assertThat(row.has("createdAt")).isTrue();
        assertThat(row.has("lastSeenAt")).isTrue();
        assertThat(row.has("passwordHash")).isFalse();
    }

    @Test
    void nonAdminGets403() throws Exception {
        when(turnstile.verify(any(), any())).thenReturn(true);
        String token = mapper.readTree(signup("not-admin@example.test", ip()).body()).path("accessToken").asText();
        assertThat(authed("GET", "/admin/users", null, token).statusCode()).isEqualTo(403);
        assertThat(authed("PUT", "/admin/users/anyone/enabled", "{\"enabled\":false}", token).statusCode()).isEqualTo(403);
    }

    @Test
    void disablingRevokesRefreshAndAccess() throws Exception {
        when(turnstile.verify(any(), any())).thenReturn(true);
        String admin = platformAdminToken();
        var signup = signup("to-disable@example.test", ip());
        JsonNode body = mapper.readTree(signup.body());
        String id = body.path("user").path("id").asText();
        String token = body.path("accessToken").asText();
        String cookie = signup.headers().allValues("Set-Cookie").stream().filter(c -> c.startsWith("datatalk_refresh="))
            .findFirst().orElseThrow().split(";")[0];
        assertThat(refresh(cookie).statusCode()).isEqualTo(200);

        var disabled = authed("PUT", "/admin/users/" + id + "/enabled", "{\"enabled\":false}", admin);
        assertThat(disabled.statusCode()).isIn(200, 204);
        assertThat(mongo.getCollection("refreshTokens").countDocuments(new org.bson.Document("userId", id))).isZero();
        assertThat(refresh(cookie).statusCode()).isEqualTo(401);
        assertThat(authed("GET", "/auth/me", null, token).statusCode()).isEqualTo(401);
        assertThat(mongo.getCollection("auditLogs").countDocuments(new org.bson.Document("operation", "ACCOUNT_DISABLED"))).isPositive();
    }

    @Test
    void adminCannotDisableSelf() throws Exception {
        String admin = platformAdminToken();
        String id = mapper.readTree(authed("GET", "/auth/me", null, admin).body()).path("id").asText();
        assertThat(authed("PUT", "/admin/users/" + id + "/enabled", "{\"enabled\":false}", admin).statusCode()).isEqualTo(409);
        assertThat(authed("GET", "/auth/me", null, admin).statusCode()).isEqualTo(200);
    }

    @Test
    void queryIsRegexSafe() throws Exception {
        when(turnstile.verify(any(), any())).thenReturn(true);
        String admin = platformAdminToken();
        signup("regex-one@example.test", ip());
        var all = authed("GET", "/admin/users?query=.*", null, admin);
        assertThat(all.statusCode()).isEqualTo(200);
        assertThat(mapper.readTree(all.body())).isEmpty();
        var literal = authed("GET", "/admin/users?query=regex-one", null, admin);
        assertThat(mapper.readTree(literal.body())).hasSize(1);
    }

    private String platformAdminToken() throws Exception {
        var setup = send("POST", "/auth/setup", mapper.writeValueAsString(java.util.Map.of("email", "platform@example.test",
            "password", ADMIN_PASSWORD, "displayName", "Platform Admin", "setupToken", SETUP_TOKEN)), ip());
        var response = setup.statusCode() == 201 ? setup : send("POST", "/auth/login", mapper.writeValueAsString(
            java.util.Map.of("email", "platform@example.test", "password", ADMIN_PASSWORD)), ip());
        assertThat(response.statusCode()).isIn(200, 201);
        return mapper.readTree(response.body()).path("accessToken").asText();
    }

    private HttpResponse<String> refresh(String cookie) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/auth/refresh"))
            .timeout(Duration.ofSeconds(12)).header("Accept", "application/json").header("Cookie", cookie)
            .header("X-Forwarded-For", ip());
        return client.send(builder.POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
    }

    private record ChatSetup(String connectionId, String conversationId) {}

    private ChatSetup chatSetup(String token) throws Exception {
        var connection = authed("POST", "/connections", "{\"name\":\"Orders\",\"type\":\"MYSQL\",\"host\":\"fixture.invalid\","
            + "\"database\":\"sales\",\"username\":\"reader\",\"password\":\"pw\"}", token);
        String connectionId = mapper.readTree(connection.body()).path("id").asText();
        var conversation = authed("POST", "/conversations", "{\"connectionId\":\"" + connectionId + "\"}", token);
        return new ChatSetup(connectionId, mapper.readTree(conversation.body()).path("id").asText());
    }

    @SuppressWarnings("unchecked")
    private void stubAnalytics(String connectionId, boolean failing) throws Exception {
        var session = org.mockito.Mockito.mock(DatabaseMcpClient.Session.class);
        when(ollama.defaultModel()).thenReturn("gemma4:26b");
        if (failing) {
            when(mcp.withSession(any(), any())).thenThrow(new IllegalStateException("analytics failure"));
            return;
        }
        when(mcp.withSession(any(), any())).thenAnswer(invocation ->
            invocation.<Function<DatabaseMcpClient.Session, ?>>getArgument(1).apply(session));
        when(session.discover(eq(connectionId), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(new Schema(connectionId,
            List.of(new Schema.Entity("orders", "TABLE", List.of(new Schema.Field("id", "INTEGER", false)), List.of()))));
        when(session.businessMetrics(connectionId)).thenReturn(List.of());
        when(ollama.generate(any(), eq("gemma4:26b"), any(), any())).thenReturn(new ModelProvider.Completion(
            "{\"query\":null,\"clarification\":\"Which year?\"}", 10, 3));
    }

    private HttpResponse<String> chat(String token, ChatSetup setup, String question) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/chat/stream"))
            .timeout(Duration.ofSeconds(20)).header("Accept", "text/event-stream").header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + token);
        String json = mapper.writeValueAsString(java.util.Map.of("conversationId", setup.conversationId(),
            "connectionId", setup.connectionId(), "question", question));
        return client.send(builder.POST(HttpRequest.BodyPublishers.ofString(json)).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private static String ip() {
        int n = SEQUENCE.incrementAndGet();
        return "198.51.100." + (n % 250 + 1) + ", 198.51.101." + n;
    }

    private HttpResponse<String> signup(String email, String forwardedFor) throws Exception {
        return send("POST", "/auth/signup", mapper.writeValueAsString(java.util.Map.of("email", email,
            "password", "a-long-enough-password", "displayName", "Test User", "captchaToken", "ok")), forwardedFor);
    }

    private HttpResponse<String> authed(String method, String path, String json, String token) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1" + path))
            .timeout(Duration.ofSeconds(12)).header("Accept", "application/json").header("Authorization", "Bearer " + token);
        var body = HttpRequest.BodyPublishers.noBody();
        if (json != null) {
            builder.header("Content-Type", "application/json");
            body = HttpRequest.BodyPublishers.ofString(json);
        }
        return client.send(builder.method(method, body).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> send(String method, String path, String json, String forwardedFor) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1" + path))
            .timeout(Duration.ofSeconds(12)).header("Accept", "application/json");
        if (forwardedFor != null) {
            builder.header("X-Forwarded-For", forwardedFor);
        }
        var body = HttpRequest.BodyPublishers.noBody();
        if (json != null) {
            builder.header("Content-Type", "application/json");
            body = HttpRequest.BodyPublishers.ofString(json);
        }
        return client.send(builder.method(method, body).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String randomSecret() {
        var value = new byte[32];
        new SecureRandom().nextBytes(value);
        return Base64.getEncoder().encodeToString(value);
    }
}
