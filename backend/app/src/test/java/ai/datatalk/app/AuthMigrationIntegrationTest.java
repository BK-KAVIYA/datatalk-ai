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
import java.util.Date;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AuthMigrationIntegrationTest {
    private static final String SETUP_TOKEN = randomSecret();
    private static final String ADMIN_PASSWORD = randomSecret();

    @Container
    static final MongoDBContainer metadata = new MongoDBContainer("mongo:8.0");

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry properties) {
        properties.add("spring.data.mongodb.uri", () -> metadata.getReplicaSetUrl("datatalk_migration_test"));
        properties.add("INITIAL_ADMIN_SETUP_TOKEN", () -> SETUP_TOKEN);
        properties.add("JWT_SECRET", AuthMigrationIntegrationTest::randomSecret);
        properties.add("CREDENTIAL_ENCRYPTION_KEY", AuthMigrationIntegrationTest::randomSecret);
    }

    @LocalServerPort
    int port;
    @Autowired
    ObjectMapper mapper;
    @Autowired
    MongoTemplate mongo;
    @Autowired
    PasswordEncoder passwords;
    @MockitoBean
    DatabaseMcpClient mcp;
    @MockitoBean
    OllamaProvider ollama;

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Test
    void legacyUserDocumentStillSignsIn() throws Exception {
        String password = randomSecret().substring(0, 24);
        mongo.getCollection("users").insertOne(new Document("_id", "legacy-viewer")
            .append("workspaceId", "default-workspace").append("email", "legacy@example.test")
            .append("displayName", "Legacy Viewer").append("passwordHash", passwords.encode(password))
            .append("role", "VIEWER").append("enabled", true).append("createdAt", new Date()));

        var login = request("POST", "/auth/login", Map.of("email", "legacy@example.test", "password", password), null);
        assertThat(login.statusCode()).isEqualTo(200);
        String token = mapper.readTree(login.body()).path("accessToken").textValue();
        var me = request("GET", "/auth/me", null, token);
        assertThat(me.statusCode()).isEqualTo(200);
        JsonNode body = mapper.readTree(me.body());
        assertThat(body.path("platformAdmin").isBoolean()).isTrue();
        assertThat(body.path("platformAdmin").asBoolean()).isFalse();
        assertThat(body.path("role").asText()).isEqualTo("VIEWER");
    }

    @Test
    void initialAdministratorBecomesPlatformAdmin() throws Exception {
        String token = adminToken();
        JsonNode me = mapper.readTree(request("GET", "/auth/me", null, token).body());
        assertThat(me.path("platformAdmin").asBoolean()).isTrue();
    }

    @Test
    void privateModeKeepsMembersAndPrometheusForWorkspaceAdmins() throws Exception {
        String admin = adminToken();
        String password = randomSecret().substring(0, 24);
        var created = request("POST", "/workspace/users", Map.of("email", "second-admin@example.test",
            "password", password, "displayName", "Second Admin", "role", "ADMIN"), admin);
        assertThat(created.statusCode()).isEqualTo(201);
        var login = request("POST", "/auth/login", Map.of("email", "second-admin@example.test", "password", password), null);
        String second = mapper.readTree(login.body()).path("accessToken").textValue();
        assertThat(request("GET", "/workspace/users", null, second).statusCode()).isEqualTo(200);
        assertThat(request("GET", "/actuator/prometheus", null, second).statusCode()).isNotEqualTo(403);
    }

    @Test
    void adminEndpointsAre404InPrivateMode() throws Exception {
        String token = adminToken();
        assertThat(request("GET", "/admin/users", null, token).statusCode()).isEqualTo(404);
        assertThat(request("PUT", "/admin/users/x/enabled", Map.of("enabled", false), token).statusCode()).isEqualTo(404);
    }

    @Test
    void signupIs404InPrivateMode() throws Exception {
        var response = request("POST", "/auth/signup", Map.of("email", "new@example.test",
            "password", "a-long-enough-password", "displayName", "New", "captchaToken", "x"), null);
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(mapper.readTree(response.body()).path("code").asText()).isEqualTo("SIGNUP_DISABLED");
    }

    @Test
    void accountDeletionIs404InPrivateMode() throws Exception {
        String token = adminToken();
        assertThat(request("DELETE", "/auth/account", Map.of("confirmEmail", "admin@example.test"), token).statusCode()).isEqualTo(404);
        assertThat(request("DELETE", "/auth/account", null, token).statusCode()).isEqualTo(404);
    }

    private String adminToken() throws Exception {
        var setup = request("POST", "/auth/setup", Map.of("email", "admin@example.test", "password", ADMIN_PASSWORD,
            "displayName", "Fixture Administrator", "setupToken", SETUP_TOKEN), null);
        var response = setup.statusCode() == 201 ? setup
            : request("POST", "/auth/login", Map.of("email", "admin@example.test", "password", ADMIN_PASSWORD), null);
        assertThat(response.statusCode()).isIn(200, 201);
        return mapper.readTree(response.body()).path("accessToken").textValue();
    }

    private HttpResponse<String> request(String method, String path, Map<String, Object> data, String token) throws Exception {
        String base = path.startsWith("/actuator") ? "http://127.0.0.1:" + port : "http://127.0.0.1:" + port + "/api/v1";
        var builder = HttpRequest.newBuilder(URI.create(base + path))
            .timeout(Duration.ofSeconds(12)).header("Accept", "application/json");
        var body = HttpRequest.BodyPublishers.noBody();
        if (data != null) {
            builder.header("Content-Type", "application/json");
            body = HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(data));
        }
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return client.send(builder.method(method, body).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String randomSecret() {
        var value = new byte[32];
        new SecureRandom().nextBytes(value);
        return Base64.getEncoder().encodeToString(value);
    }
}
