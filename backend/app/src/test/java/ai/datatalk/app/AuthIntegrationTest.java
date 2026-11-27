package ai.datatalk.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.datatalk.ai.OllamaProvider;
import ai.datatalk.mcp.DatabaseMcpClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Exercises public sign-up, e-mail verification, password reset, session rotation, workspace isolation and
 * Google OpenID Connect against a real MongoDB and a local OpenID provider that signs ID tokens with an RSA key.
 * Only the SMTP transport is replaced, so the test can read the links that would be e-mailed.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AuthIntegrationTest {
    private static final String CLIENT_ID = "datatalk-test.apps.googleusercontent.com";
    private static final String DEMO_PASSWORD = "demo-" + UUID.randomUUID();
    private static final RSAKey SIGNING_KEY;
    private static final HttpServer PROVIDER;
    private static volatile Map<String, Object> nextIdToken = Map.of();
    private static volatile String expectedChallenge;

    static {
        try {
            SIGNING_KEY = new RSAKeyGenerator(2048).keyID("test-key").generate();
            PROVIDER = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            PROVIDER.createContext("/certs", exchange -> reply(exchange, 200,
                new JWKSet(SIGNING_KEY.toPublicJWK()).toString()));
            PROVIDER.createContext("/token", exchange -> {
                var form = Arrays.stream(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).split("&"))
                    .map(pair -> pair.split("=", 2))
                    .collect(Collectors.toMap(pair -> pair[0], pair -> URLDecoder.decode(pair[1], StandardCharsets.UTF_8)));
                boolean pkce = expectedChallenge != null && expectedChallenge.equals(s256(form.get("code_verifier")));
                if (!"valid-code".equals(form.get("code")) || !pkce || !CLIENT_ID.equals(form.get("client_id"))) {
                    reply(exchange, 400, "{\"error\":\"invalid_grant\"}");
                    return;
                }
                reply(exchange, 200, "{\"access_token\":\"x\",\"token_type\":\"Bearer\",\"id_token\":\"" + sign(nextIdToken) + "\"}");
            });
            PROVIDER.start();
        } catch (Exception error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    @Container
    static final MongoDBContainer metadata = new MongoDBContainer("mongo:8.0");

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry properties) {
        String provider = "http://127.0.0.1:" + PROVIDER.getAddress().getPort();
        properties.add("spring.data.mongodb.uri", () -> metadata.getReplicaSetUrl("datatalk_auth_test"));
        properties.add("JWT_SECRET", AuthIntegrationTest::randomSecret);
        properties.add("CREDENTIAL_ENCRYPTION_KEY", AuthIntegrationTest::randomSecret);
        properties.add("AUTH_COOKIE_SECURE", () -> "false");
        properties.add("AUTH_REFRESH_REUSE_GRACE_SECONDS", () -> "0");
        properties.add("AUTH_RATE_LIMIT_PER_MINUTE", () -> "1000");
        properties.add("APP_PUBLIC_URL", () -> "http://app.test");
        properties.add("GOOGLE_CLIENT_ID", () -> CLIENT_ID);
        properties.add("GOOGLE_CLIENT_SECRET", () -> "test-secret");
        properties.add("GOOGLE_AUTHORIZATION_URI", () -> provider + "/authorize");
        properties.add("GOOGLE_TOKEN_URI", () -> provider + "/token");
        properties.add("GOOGLE_JWK_SET_URI", () -> provider + "/certs");
        properties.add("DEMO_DB_READ_PASSWORD", () -> DEMO_PASSWORD);
    }

    @AfterAll
    static void stopProvider() {
        PROVIDER.stop(0);
    }

    @LocalServerPort
    int port;
    @Autowired
    ObjectMapper mapper;
    @Autowired
    MongoTemplate mongo;
    @MockitoBean
    MailService mail;
    @MockitoBean
    DatabaseMcpClient mcp;
    @MockitoBean
    OllamaProvider ollama;

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeEach
    void mailIsConfigured() {
        clearInvocations(mail);
        when(mail.available()).thenReturn(true);
        when(mail.link(anyString())).thenAnswer(call -> "http://app.test" + call.getArgument(0));
    }

    @Test
    void registersVerifiesAndResetsAPasswordWithoutRevealingAccounts() throws Exception {
        var providers = json(call("GET", "/auth/providers", null, null, null), 200);
        assertThat(providers.path("registration").asBoolean()).isTrue();
        assertThat(providers.path("emailVerification").asBoolean()).isTrue();
        assertThat(providers.path("google").asBoolean()).isTrue();

        String email = unique("ada");
        String password = randomSecret();
        var registered = call("POST", "/auth/register", Map.of("email", email, "password", password, "displayName", "Ada"), null, null);
        assertThat(json(registered, 202).path("verificationRequired").asBoolean()).isTrue();
        assertThat(registered.headers().firstValue("Set-Cookie")).isEmpty();
        String verifyLink = mailedLink(email, "Verify your DataTalk AI email address");

        var early = call("POST", "/auth/login", Map.of("email", email, "password", password), null, null);
        assertThat(json(early, 403).path("code").asText()).isEqualTo("EMAIL_NOT_VERIFIED");

        // A second sign-up with the same address gets the same answer; the owner is told by e-mail instead.
        var duplicate = call("POST", "/auth/register", Map.of("email", email.toUpperCase(), "password", randomSecret(),
            "displayName", "Impostor"), null, null);
        assertThat(json(duplicate, 202).path("verificationRequired").asBoolean()).isTrue();
        mailedLink(email, "Your DataTalk AI account");

        String token = verifyLink.substring(verifyLink.indexOf("token=") + 6);
        var verified = json(call("POST", "/auth/verify-email", Map.of("token", token), null, null), 200);
        var user = verified.path("user");
        assertThat(user.path("role").asText()).isEqualTo("OWNER");
        assertThat(user.path("platformRole").asText()).isEqualTo("USER");
        assertThat(user.path("onboarded").asBoolean()).isFalse();
        assertThat(user.path("workspaceId").asText()).isNotEqualTo("default-workspace");
        var workspace = mongo.findById(user.path("workspaceId").asText(), Document.class, "workspaces");
        assertThat(workspace.getBoolean("personal")).isTrue();
        assertThat(workspace.getString("ownerId")).isEqualTo(user.path("id").asText());
        assertThat(call("POST", "/auth/verify-email", Map.of("token", token), null, null).statusCode()).isEqualTo(400);

        var remembered = call("POST", "/auth/login", Map.of("email", email, "password", password, "rememberMe", true), null, null);
        assertThat(setCookie(remembered, "datatalk_refresh")).contains("Max-Age=").contains("HttpOnly").contains("SameSite=Strict");
        var browserOnly = call("POST", "/auth/login", Map.of("email", email, "password", password), null, null);
        assertThat(setCookie(browserOnly, "datatalk_refresh")).doesNotContain("Max-Age=");
        String oldCookie = cookie(browserOnly, "datatalk_refresh");

        String nobody = unique("nobody");
        assertThat(call("POST", "/auth/password/forgot", Map.of("email", nobody), null, null).statusCode()).isEqualTo(202);
        verify(mail, never()).send(eq(nobody), anyString(), anyString(), anyString(), anyString(), anyString());
        assertThat(call("POST", "/auth/password/forgot", Map.of("email", email), null, null).statusCode()).isEqualTo(202);
        String resetLink = mailedLink(email, "Reset your DataTalk AI password");
        String resetToken = resetLink.substring(resetLink.indexOf("token=") + 6);
        assertThat(json(call("POST", "/auth/password/reset", Map.of("token", resetToken, "password", "short"), null, null), 400)
            .path("code").asText()).isEqualTo("INVALID_PASSWORD");
        String newPassword = randomSecret();
        assertThat(call("POST", "/auth/password/reset", Map.of("token", resetToken, "password", newPassword), null, null)
            .statusCode()).isEqualTo(204);
        assertThat(call("POST", "/auth/password/reset", Map.of("token", resetToken, "password", randomSecret()), null, null)
            .statusCode()).isEqualTo(400);
        assertThat(call("POST", "/auth/refresh", null, null, oldCookie).statusCode()).isEqualTo(401);
        assertThat(call("POST", "/auth/login", Map.of("email", email, "password", password), null, null).statusCode()).isEqualTo(401);
        assertThat(call("POST", "/auth/login", Map.of("email", email, "password", newPassword), null, null).statusCode()).isEqualTo(200);
    }

    @Test
    void rotatesRefreshTokensRevokesReusedOnesAndManagesSessions() throws Exception {
        var account = registerVerified("rotate");
        var first = call("POST", "/auth/login", Map.of("email", account.email(), "password", account.password()), null, null);
        String c1 = cookie(first, "datatalk_refresh");
        var rotated = call("POST", "/auth/refresh", null, null, c1);
        String c2 = cookie(rotated, "datatalk_refresh");
        assertThat(c2).isNotEqualTo(c1);
        // Presenting the rotated-out token again signals theft: the whole session ends, including the new token.
        assertThat(call("POST", "/auth/refresh", null, null, c1).statusCode()).isEqualTo(401);
        assertThat(call("POST", "/auth/refresh", null, null, c2).statusCode()).isEqualTo(401);

        String access = json(call("POST", "/auth/login", Map.of("email", account.email(), "password", account.password()), null, null), 200)
            .path("accessToken").asText();
        call("POST", "/auth/login", Map.of("email", account.email(), "password", account.password()), null, null);
        var sessions = json(call("GET", "/auth/sessions", null, access, null), 200);
        assertThat(sessions.size()).isGreaterThanOrEqualTo(2);
        assertThat(sessions.findValues("current").stream().filter(JsonNode::asBoolean).count()).isEqualTo(1);
        assertThat(json(call("POST", "/auth/sessions/revoke-others", null, access, null), 200).path("revoked").asLong())
            .isGreaterThanOrEqualTo(1);
        assertThat(json(call("GET", "/auth/sessions", null, access, null), 200).size()).isEqualTo(1);
    }

    @Test
    void keepsPersonalWorkspacesApartAndPlatformSettingsCentral() throws Exception {
        var alice = registerVerified("alice");
        var bob = registerVerified("bob");
        assertThat(alice.workspaceId()).isNotEqualTo(bob.workspaceId());

        String conversation = json(call("POST", "/conversations", Map.of("title", "Alice only"), alice.token(), null), 201)
            .path("id").asText();
        assertThat(call("GET", "/conversations/" + conversation, null, bob.token(), null).statusCode()).isEqualTo(404);
        assertThat(call("DELETE", "/conversations/" + conversation, null, bob.token(), null).statusCode()).isEqualTo(404);
        assertThat(json(call("GET", "/conversations", null, bob.token(), null), 200).size()).isZero();

        var demo = call("POST", "/onboarding/demo", null, alice.token(), null);
        assertThat(json(demo, 201).size()).isEqualTo(2);
        assertThat(demo.body()).doesNotContain(DEMO_PASSWORD).contains("\"demo\":true");
        String demoId = mapper.readTree(demo.body()).get(0).path("id").asText();
        assertThat(call("GET", "/connections/" + demoId, null, bob.token(), null).statusCode()).isEqualTo(404);
        assertThat(json(call("GET", "/connections", null, bob.token(), null), 200).size()).isZero();
        assertThat(json(call("PUT", "/connections/" + demoId, Map.of("name", "Repointed", "type", "MYSQL",
            "host", "attacker.example", "database", "sales"), alice.token(), null), 400).path("code").asText())
            .isEqualTo("DEMO_CONNECTION_READ_ONLY");

        var members = json(call("GET", "/workspace/users", null, bob.token(), null), 200);
        assertThat(members.size()).isEqualTo(1);
        assertThat(members.get(0).path("email").asText()).isEqualTo(bob.email());
        assertThat(json(call("POST", "/workspace/users", Map.of("email", unique("owner2"), "password", randomSecret(),
            "displayName", "Second owner", "role", "OWNER"), bob.token(), null), 400).path("code").asText()).isEqualTo("INVALID_ROLE");

        // A workspace owner or administrator is not a platform administrator.
        assertThat(call("POST", "/models/gemma/test", null, bob.token(), null).statusCode()).isEqualTo(403);
        var metrics = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/prometheus"))
            .header("Authorization", "Bearer " + bob.token()).GET().build();
        assertThat(client.send(metrics, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);

        assertThat(json(call("POST", "/onboarding/complete", null, alice.token(), null), 200).path("onboarded").asBoolean()).isTrue();
    }

    @Test
    void signsInWithGoogleAndRejectsTamperedOrReplayedResponses() throws Exception {
        String email = unique("grace");
        var completed = googleFlow(Map.of("sub", "google-123", "email", email, "email_verified", true, "name", "Grace"), true);
        assertThat(completed.headers().firstValue("Location")).hasValue("/");
        var session = json(call("POST", "/auth/refresh", null, null, cookie(completed, "datatalk_refresh")), 200);
        assertThat(session.path("user").path("google").asBoolean()).isTrue();
        assertThat(session.path("user").path("hasPassword").asBoolean()).isFalse();
        assertThat(session.path("user").path("role").asText()).isEqualTo("OWNER");

        // Same Google subject signs in to the same account.
        var again = googleFlow(Map.of("sub", "google-123", "email", email, "email_verified", true), true);
        var second = json(call("POST", "/auth/refresh", null, null, cookie(again, "datatalk_refresh")), 200);
        assertThat(second.path("user").path("id").asText()).isEqualTo(session.path("user").path("id").asText());

        assertThat(googleFlow(Map.of("sub", "google-9", "email", unique("x"), "email_verified", true, "nonce", "forged"), true)
            .headers().firstValue("Location")).hasValue("/login?error=google_failed");
        assertThat(googleFlow(Map.of("sub", "google-9", "email", unique("x"), "email_verified", true, "aud", "another-client"), true)
            .headers().firstValue("Location")).hasValue("/login?error=google_failed");
        assertThat(googleFlow(Map.of("sub", "google-9", "email", unique("x"), "email_verified", false), true)
            .headers().firstValue("Location")).hasValue("/login?error=google_unverified");

        var start = call("GET", "/auth/google/start", null, null, null);
        String state = query(start.headers().firstValue("Location").orElseThrow()).get("state");
        var crossSite = callback(state, "valid-code", "datatalk_oauth=" + randomToken());
        assertThat(crossSite.headers().firstValue("Location")).hasValue("/login?error=google_failed");
        var replay = callback(state, "valid-code", "datatalk_oauth=" + state);
        assertThat(replay.headers().firstValue("Location")).hasValue("/login?error=google_failed");
    }

    @Test
    void googleSignInRemovesThePasswordOfAnUnverifiedAccountWithTheSameAddress() throws Exception {
        String victim = unique("victim");
        String attackerPassword = randomSecret();
        assertThat(call("POST", "/auth/register", Map.of("email", victim, "password", attackerPassword,
            "displayName", "Squatter"), null, null).statusCode()).isEqualTo(202);
        var completed = googleFlow(Map.of("sub", "google-victim", "email", victim, "email_verified", true), false);
        assertThat(completed.headers().firstValue("Location")).hasValue("/");
        assertThat(call("POST", "/auth/login", Map.of("email", victim, "password", attackerPassword), null, null).statusCode())
            .isEqualTo(401);
    }

    private HttpResponse<String> googleFlow(Map<String, Object> claims, boolean remember) throws Exception {
        var start = call("GET", "/auth/google/start?remember=" + remember, null, null, null);
        assertThat(start.statusCode()).isEqualTo(302);
        var parameters = query(start.headers().firstValue("Location").orElseThrow());
        assertThat(parameters).containsEntry("client_id", CLIENT_ID).containsEntry("code_challenge_method", "S256");
        expectedChallenge = parameters.get("code_challenge");
        var token = new HashMap<String, Object>(Map.of("iss", "https://accounts.google.com", "aud", CLIENT_ID,
            "nonce", parameters.get("nonce")));
        token.putAll(claims);
        nextIdToken = token;
        return callback(parameters.get("state"), "valid-code", cookie(start, "datatalk_oauth"));
    }

    private HttpResponse<String> callback(String state, String code, String cookie) throws Exception {
        var response = call("GET", "/auth/google/callback?state=" + state + "&code=" + code, null, null, cookie);
        assertThat(response.statusCode()).isEqualTo(302);
        return response;
    }

    private Account registerVerified(String name) throws Exception {
        String email = unique(name);
        String password = randomSecret();
        assertThat(call("POST", "/auth/register", Map.of("email", email, "password", password, "displayName", name), null, null)
            .statusCode()).isEqualTo(202);
        String link = mailedLink(email, "Verify your DataTalk AI email address");
        var session = json(call("POST", "/auth/verify-email", Map.of("token", link.substring(link.indexOf("token=") + 6)),
            null, null), 200);
        return new Account(email, password, session.path("accessToken").asText(), session.path("user").path("workspaceId").asText());
    }

    private String mailedLink(String to, String subject) {
        var links = ArgumentCaptor.forClass(String.class);
        verify(mail, atLeastOnce()).send(eq(to), eq(subject), anyString(), anyString(), links.capture(), anyString());
        return links.getValue();
    }

    private HttpResponse<String> call(String method, String path, Map<String, Object> data, String token, String cookie)
        throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1" + path))
            .timeout(Duration.ofSeconds(20)).header("Accept", "application/json");
        var body = HttpRequest.BodyPublishers.noBody();
        if (data != null) {
            builder.header("Content-Type", "application/json");
            body = HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(data));
        }
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (cookie != null) {
            builder.header("Cookie", cookie);
        }
        return client.send(builder.method(method, body).build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode json(HttpResponse<String> response, int status) throws Exception {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return mapper.readTree(response.body());
    }

    private static String setCookie(HttpResponse<?> response, String name) {
        return response.headers().allValues("Set-Cookie").stream().filter(value -> value.startsWith(name + "="))
            .findFirst().orElseThrow();
    }

    private static String cookie(HttpResponse<?> response, String name) {
        return setCookie(response, name).split(";", 2)[0];
    }

    private static Map<String, String> query(String location) {
        return Arrays.stream(URI.create(location).getRawQuery().split("&")).map(pair -> pair.split("=", 2))
            .collect(Collectors.toMap(pair -> pair[0], pair -> URLDecoder.decode(pair[1], StandardCharsets.UTF_8)));
    }

    private static String sign(Map<String, Object> claims) {
        try {
            var builder = new JWTClaimsSet.Builder().issueTime(new Date())
                .expirationTime(new Date(System.currentTimeMillis() + 300_000));
            claims.forEach(builder::claim);
            var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(SIGNING_KEY.getKeyID()).build(), builder.build());
            jwt.sign(new RSASSASigner(SIGNING_KEY));
            return jwt.serialize();
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    private static String s256(String verifier) {
        try {
            return verifier == null ? null : Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    private static void reply(com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static String unique(String name) {
        return name + "-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
    }

    private static String randomToken() {
        var value = new byte[32];
        new SecureRandom().nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private static String randomSecret() {
        var value = new byte[32];
        new SecureRandom().nextBytes(value);
        return Base64.getEncoder().encodeToString(value);
    }

    private record Account(String email, String password, String token, String workspaceId) {}
}
