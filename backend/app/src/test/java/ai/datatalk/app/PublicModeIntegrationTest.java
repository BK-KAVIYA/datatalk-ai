package ai.datatalk.app;

import ai.datatalk.ai.OllamaProvider;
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
import org.junit.jupiter.api.Disabled;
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

@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PublicModeIntegrationTest {
    @Container
    static final MongoDBContainer metadata = new MongoDBContainer("mongo:8.0");

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry properties) {
        properties.add("spring.data.mongodb.uri", () -> metadata.getReplicaSetUrl("datatalk_public_test"));
        properties.add("INITIAL_ADMIN_SETUP_TOKEN", PublicModeIntegrationTest::randomSecret);
        properties.add("JWT_SECRET", PublicModeIntegrationTest::randomSecret);
        properties.add("CREDENTIAL_ENCRYPTION_KEY", PublicModeIntegrationTest::randomSecret);
        properties.add("PUBLIC_SIGNUP_ENABLED", () -> "true");
    }

    @LocalServerPort
    int port;
    @Autowired
    ObjectMapper mapper;
    @MockitoBean
    DatabaseMcpClient mcp;
    @MockitoBean
    OllamaProvider ollama;

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Test
    void optionsReportPublicMode() throws Exception {
        var response = send("GET", "/auth/options", null, null);
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode body = mapper.readTree(response.body());
        assertThat(body.path("publicSignup").asBoolean()).isTrue();
        assertThat(body.path("emailSignup").asBoolean()).isFalse();
        assertThat(body.path("providers").isArray()).isTrue();
        assertThat(body.path("providers")).isEmpty();
        assertThat(body.path("turnstileSiteKey").isNull()).isTrue();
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
    @Disabled("enabled in Task 3")
    void membersEndpointsRefusedForNonPlatformAdmins() throws Exception {
        // Task 3: sign up a user by email (workspace ADMIN, not platform admin), then expect 403 on the
        // members endpoints because public mode requires a platform administrator.
        String token = null;
        assertThat(token).isNotNull();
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
