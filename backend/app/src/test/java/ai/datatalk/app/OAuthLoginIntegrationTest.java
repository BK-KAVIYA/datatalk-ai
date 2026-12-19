package ai.datatalk.app;

import static org.assertj.core.api.Assertions.assertThat;

import ai.datatalk.ai.OllamaProvider;
import ai.datatalk.mcp.DatabaseMcpClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.security.config.oauth2.client.CommonOAuth2Provider;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Drives the GitHub sign-in end to end against a local stub of GitHub's OAuth and API endpoints. */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OAuthLoginIntegrationTest {
    @Container
    static final MongoDBContainer metadata = new MongoDBContainer("mongo:8.0");

    private static final HttpServer GITHUB = startStub();
    private static final AtomicInteger SEQUENCE = new AtomicInteger(1000);

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry properties) {
        properties.add("spring.data.mongodb.uri", () -> metadata.getReplicaSetUrl("datatalk_oauth_login_test"));
        properties.add("JWT_SECRET", OAuthLoginIntegrationTest::randomSecret);
        properties.add("CREDENTIAL_ENCRYPTION_KEY", OAuthLoginIntegrationTest::randomSecret);
        properties.add("PUBLIC_SIGNUP_ENABLED", () -> "true");
        properties.add("GITHUB_CLIENT_ID", () -> "test-client");
        properties.add("GITHUB_CLIENT_SECRET", () -> "test-secret");
    }

    @TestConfiguration
    static class StubRegistrations {
        @Bean
        @Primary
        ClientRegistrationRepository stubRegistrations() {
            String stub = "http://127.0.0.1:" + GITHUB.getAddress().getPort();
            return new InMemoryClientRegistrationRepository(CommonOAuth2Provider.GITHUB.getBuilder("github")
                .clientId("test-client").clientSecret("test-secret")
                .redirectUri("{baseUrl}" + OAuthClients.CALLBACK_PATH).scope("read:user", "user:email")
                .authorizationUri(stub + "/login/oauth/authorize")
                .tokenUri(stub + "/login/oauth/access_token")
                .userInfoUri(stub + "/user").build());
        }
    }

    @AfterAll
    static void stopStub() {
        GITHUB.stop(0);
    }

    @LocalServerPort
    int port;
    @Autowired
    ObjectMapper mapper;
    @Autowired
    MongoTemplate mongo;
    @MockitoBean
    DatabaseMcpClient mcp;
    @MockitoBean
    OllamaProvider ollama;

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Test
    void githubSignInCreatesAccountAndSession() throws Exception {
        int id = SEQUENCE.incrementAndGet();
        String ip = ip();
        var callback = signIn(id, "Octo" + id + "@Example.TEST", ip);
        assertThat(callback.statusCode()).isEqualTo(302);
        assertThat(callback.headers().firstValue("Location")).contains("/auth/complete");
        assertThat(callback.headers().allValues("Set-Cookie"))
            .anyMatch(c -> c.startsWith("datatalk_oauth=;") && c.contains("Max-Age=0"))
            .noneMatch(c -> c.startsWith("JSESSIONID"));
        String refreshCookie = cookie(callback, "datatalk_refresh").orElseThrow();
        assertThat(callback.headers().allValues("Set-Cookie")).filteredOn(c -> c.startsWith("datatalk_refresh="))
            .singleElement().satisfies(c -> assertThat(c).contains("Path=/api/v1/auth").contains("HttpOnly")
                .contains("SameSite=Strict"));

        var refresh = send(HttpRequest.newBuilder(api("/api/v1/auth/refresh"))
            .header("Cookie", "datatalk_refresh=" + refreshCookie).POST(HttpRequest.BodyPublishers.noBody()));
        assertThat(refresh.statusCode()).isEqualTo(200);
        JsonNode user = mapper.readTree(refresh.body()).path("user");
        assertThat(user.path("email").asText()).isEqualTo("octo" + id + "@example.test");
        assertThat(user.path("workspaceId").asText()).startsWith("ws_");
        assertThat(user.path("role").asText()).isEqualTo("ADMIN");
        assertThat(user.path("platformAdmin").asBoolean()).isFalse();
        assertThat(mongo.getCollection("workspaces").countDocuments(
            new Document("_id", user.path("workspaceId").asText()))).isEqualTo(1);
        assertThat(mongo.getCollection("auditLogs").countDocuments(
            new Document("operation", "SIGNUP_GITHUB").append("userId", user.path("id").asText()))).isEqualTo(1);

        var again = signIn(id, "Octo" + id + "@Example.TEST", ip);
        assertThat(again.headers().firstValue("Location")).contains("/auth/complete");
        var second = send(HttpRequest.newBuilder(api("/api/v1/auth/refresh"))
            .header("Cookie", "datatalk_refresh=" + cookie(again, "datatalk_refresh").orElseThrow())
            .POST(HttpRequest.BodyPublishers.noBody()));
        assertThat(mapper.readTree(second.body()).path("user").path("id").asText()).isEqualTo(user.path("id").asText());
        assertThat(mongo.getCollection("auditLogs").countDocuments(
            new Document("operation", "OAUTH_LOGIN").append("userId", user.path("id").asText()))).isEqualTo(1);
    }

    @Test
    void githubWithoutVerifiedEmailIsRefused() throws Exception {
        long before = mongo.getCollection("users").countDocuments();
        var callback = signIn(SEQUENCE.incrementAndGet(), "", ip());
        assertThat(callback.statusCode()).isEqualTo(302);
        assertThat(callback.headers().firstValue("Location")).contains("/login?error=no_verified_email");
        assertThat(cookie(callback, "datatalk_refresh")).isEmpty();
        assertThat(mongo.getCollection("users").countDocuments()).isEqualTo(before);
    }

    @Test
    void existingEmailIsRefused() throws Exception {
        int id = SEQUENCE.incrementAndGet();
        String ip = ip();
        assertThat(signIn(id, "shared" + id + "@example.test", ip).headers().firstValue("Location"))
            .contains("/auth/complete");
        var other = signIn(SEQUENCE.incrementAndGet(), "Shared" + id + "@EXAMPLE.test", ip);
        assertThat(other.headers().firstValue("Location")).contains("/login?error=email_in_use");
    }

    @Test
    void providerSignupSharesSignupRateLimit() throws Exception {
        String ip = ip();
        for (int i = 0; i < 5; i++) {
            int id = SEQUENCE.incrementAndGet();
            assertThat(signIn(id, "limit" + id + "@example.test", ip).headers().firstValue("Location"))
                .contains("/auth/complete");
        }
        long before = mongo.getCollection("users").countDocuments();
        int id = SEQUENCE.incrementAndGet();
        var sixth = signIn(id, "limit" + id + "@example.test", ip);
        assertThat(sixth.headers().firstValue("Location")).contains("/login?error=rate_limited");
        assertThat(mongo.getCollection("users").countDocuments()).isEqualTo(before);
    }

    @Test
    void callbackWithWrongStateFails() throws Exception {
        String ip = ip();
        var start = start(ip);
        String oauthCookie = cookie(start, "datatalk_oauth").orElseThrow();
        var callback = send(HttpRequest.newBuilder(api("/api/v1/auth/oauth2/callback/github?code="
                + code(SEQUENCE.incrementAndGet(), "wrong@example.test") + "&state=not-the-state"))
            .header("Cookie", "datatalk_oauth=" + oauthCookie).header("X-Forwarded-For", ip).GET());
        assertThat(callback.statusCode()).isEqualTo(302);
        assertThat(callback.headers().firstValue("Location")).contains("/login?error=oauth_failed");
        assertThat(cookie(callback, "datatalk_refresh")).isEmpty();
    }

    @Test
    void callbackWithoutRequestCookieFails() throws Exception {
        var callback = send(HttpRequest.newBuilder(api("/api/v1/auth/oauth2/callback/github?code=x&state=y"))
            .header("X-Forwarded-For", ip()).GET());
        assertThat(callback.statusCode()).isEqualTo(302);
        assertThat(callback.headers().firstValue("Location")).contains("/login?error=oauth_failed");
    }

    @Test
    void startIsRateLimitedPerIp() throws Exception {
        String ip = ip();
        for (int i = 0; i < 20; i++) {
            var start = start(ip);
            assertThat(start.headers().firstValue("Location")).hasValueSatisfying(l -> assertThat(l).startsWith(
                "http://127.0.0.1:" + GITHUB.getAddress().getPort() + "/login/oauth/authorize"));
        }
        var limited = start(ip);
        assertThat(limited.statusCode()).isEqualTo(302);
        assertThat(limited.headers().firstValue("Location")).contains("/login?error=rate_limited");
        assertThat(start(ip()).headers().firstValue("Location")).hasValueSatisfying(l -> assertThat(l)
            .contains("/login/oauth/authorize"));
    }

    @Test
    void unauthenticatedApiStillAnswers401() throws Exception {
        var me = send(HttpRequest.newBuilder(api("/api/v1/auth/me")).GET());
        assertThat(me.statusCode()).isEqualTo(401);
        assertThat(mapper.readTree(me.body()).path("code").asText()).isEqualTo("UNAUTHENTICATED");
    }

    private HttpResponse<String> signIn(int githubId, String email, String ip) throws Exception {
        var start = start(ip);
        assertThat(start.statusCode()).isEqualTo(302);
        URI authorize = URI.create(start.headers().firstValue("Location").orElseThrow());
        String state = queryParam(authorize, "state");
        assertThat(queryParam(authorize, "redirect_uri"))
            .isEqualTo("http://127.0.0.1:" + port + "/api/v1/auth/oauth2/callback/github");
        String oauthCookie = cookie(start, "datatalk_oauth").orElseThrow();
        return send(HttpRequest.newBuilder(api("/api/v1/auth/oauth2/callback/github?code=" + code(githubId, email)
                + "&state=" + URLEncoder.encode(state, StandardCharsets.UTF_8)))
            .header("Cookie", "datatalk_oauth=" + oauthCookie).header("X-Forwarded-For", ip).GET());
    }

    private HttpResponse<String> start(String ip) throws Exception {
        return send(HttpRequest.newBuilder(api("/api/v1/auth/oauth2/authorization/github"))
            .header("X-Forwarded-For", ip).GET());
    }

    private HttpResponse<String> send(HttpRequest.Builder builder) throws Exception {
        return client.send(builder.timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI api(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static Optional<String> cookie(HttpResponse<?> response, String name) {
        return response.headers().allValues("Set-Cookie").stream()
            .filter(c -> c.startsWith(name + "="))
            .map(c -> c.substring(name.length() + 1, c.indexOf(';') < 0 ? c.length() : c.indexOf(';')))
            .filter(v -> !v.isEmpty())
            .findFirst();
    }

    private static String queryParam(URI uri, String name) {
        for (String pair : uri.getRawQuery().split("&")) {
            int eq = pair.indexOf('=');
            if (pair.substring(0, eq).equals(name)) {
                return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("missing " + name + " in " + uri);
    }

    /** The stub's authorization code carries the GitHub user it should answer for. */
    private static String code(int githubId, String email) {
        return Base64.getUrlEncoder().withoutPadding()
            .encodeToString((githubId + ":" + email).getBytes(StandardCharsets.UTF_8));
    }

    private static String ip() {
        int n = SEQUENCE.incrementAndGet();
        return "198.51." + (n / 250 % 250) + "." + (n % 250 + 1);
    }

    private static HttpServer startStub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/login/oauth/access_token", exchange -> {
                String form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String code = "";
                for (String pair : form.split("&")) {
                    if (pair.startsWith("code=")) {
                        code = URLDecoder.decode(pair.substring(5), StandardCharsets.UTF_8);
                    }
                }
                // The access token is the code itself, so the user endpoints know who is asking.
                respond(exchange, "{\"access_token\":\"" + code + "\",\"token_type\":\"bearer\",\"scope\":\"read:user\"}");
            });
            server.createContext("/user", exchange -> {
                String[] user = user(exchange);
                if (exchange.getRequestURI().getPath().equals("/user/emails")) {
                    respond(exchange, user[1].isEmpty() ? "[]"
                        : "[{\"email\":\"" + user[1] + "\",\"primary\":true,\"verified\":true}]");
                } else {
                    respond(exchange, "{\"id\":" + user[0] + ",\"login\":\"octo" + user[0] + "\",\"name\":\"Octo "
                        + user[0] + "\"}");
                }
            });
            server.start();
            return server;
        } catch (IOException error) {
            throw new IllegalStateException(error);
        }
    }

    private static String[] user(HttpExchange exchange) {
        String token = exchange.getRequestHeaders().getFirst("Authorization").substring("Bearer ".length());
        String decoded = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
        int colon = decoded.indexOf(':');
        return new String[] {decoded.substring(0, colon), decoded.substring(colon + 1)};
    }

    private static void respond(HttpExchange exchange, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private static String randomSecret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
