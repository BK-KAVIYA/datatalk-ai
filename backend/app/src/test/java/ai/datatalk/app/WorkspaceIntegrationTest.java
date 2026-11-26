package ai.datatalk.app;

import ai.datatalk.ai.ModelProvider;
import ai.datatalk.ai.OllamaProvider;
import ai.datatalk.mcp.DatabaseMcpClient;
import ai.datatalk.mcp.DatabaseMcpClient.BusinessMetric;
import ai.datatalk.shared.QueryResult;
import ai.datatalk.shared.Schema;
import ai.datatalk.shared.Uql;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.prompt.Prompt;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WorkspaceIntegrationTest {
    private static final String WORKSPACE = "default-workspace";
    private static final String MODEL = "gemma4:26b";
    private static final String SETUP_TOKEN = randomSecret();
    private static final String ADMIN_PASSWORD = randomSecret();

    @Container
    static final MongoDBContainer metadata = new MongoDBContainer("mongo:8.0");

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry properties) {
        properties.add("spring.data.mongodb.uri", () -> metadata.getReplicaSetUrl("datatalk_test"));
        properties.add("INITIAL_ADMIN_SETUP_TOKEN", () -> SETUP_TOKEN);
        properties.add("JWT_SECRET", WorkspaceIntegrationTest::randomSecret);
        properties.add("CREDENTIAL_ENCRYPTION_KEY", WorkspaceIntegrationTest::randomSecret);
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
    void authenticatesAndPersistsAClarificationAndReadOnlyQuery() throws Exception {
        assertThat(request("GET", "/connections", null, null).statusCode()).isEqualTo(401);
        var setup = request("POST", "/auth/setup", Map.of("email", "admin@example.test", "password", ADMIN_PASSWORD,
            "displayName", "Fixture Administrator", "setupToken", SETUP_TOKEN), null);
        assertThat(setup.statusCode()).isEqualTo(201);
        String initialCookie = cookie(setup);
        var refreshed = send("POST", "/auth/refresh", null, null, "Cookie", initialCookie);
        assertThat(refreshed.statusCode()).isEqualTo(200);
        assertThat(cookie(refreshed)).isNotEqualTo(initialCookie);
        assertThat(send("POST", "/auth/refresh", null, null, "Cookie", initialCookie).statusCode()).isEqualTo(401);
        String admin = mapper.readTree(refreshed.body()).path("accessToken").textValue();

        String dbPassword = randomSecret();
        var connection = request("POST", "/connections", Map.of("name", "Synthetic orders", "type", "MYSQL",
            "host", "fixture.invalid", "database", "sales", "username", "reader", "password", dbPassword), admin);
        String connectionId = json(connection, 201).path("id").textValue();
        assertThat(connection.body()).doesNotContain(dbPassword, "encryptedSecret");
        var record = mongo.findById(connectionId, Document.class, "connections");
        assertThat(record.getString("encryptedSecret")).isNotBlank().isNotEqualTo(dbPassword);

        String viewerPassword = randomSecret();
        json(request("POST", "/workspace/users", Map.of("email", "viewer@example.test", "password", viewerPassword,
            "displayName", "Fixture Viewer", "role", "VIEWER"), admin), 201);
        String viewer = json(request("POST", "/auth/login", Map.of(
            "email", "viewer@example.test", "password", viewerPassword), null), 200).path("accessToken").textValue();
        String conversation = json(request("POST", "/conversations", Map.of("connectionId", connectionId), admin), 201)
            .path("id").textValue();
        assertThat(request("GET", "/conversations/" + conversation, null, viewer).statusCode()).isEqualTo(404);
        var inaccessible = send("POST", "/chat/stream", Map.of("conversationId", conversation,
            "connectionId", connectionId, "question", "How many orders?"), viewer, "Accept", "text/event-stream");
        assertThat(json(inaccessible, 404).path("code").asText()).isEqualTo("NOT_FOUND");

        var session = mock(DatabaseMcpClient.Session.class);
        when(mcp.withSession(eq(WORKSPACE), any())).thenAnswer(invocation ->
            invocation.<Function<DatabaseMcpClient.Session, ?>>getArgument(1).apply(session));
        when(session.discover(connectionId, false)).thenReturn(new Schema(connectionId, List.of(
            new Schema.Entity("orders", "TABLE", List.of(new Schema.Field("id", "INTEGER", false)), List.of()))));
        when(session.businessMetrics(connectionId)).thenReturn(List.of(
            new BusinessMetric("order_volume", "Order volume", "orders", "id", "ORDERS", List.of("volume"))));
        var data = new QueryResult(List.of("count"), List.of(Map.of("count", 30)), "SELECT COUNT(*)", 5, false);
        when(session.execute(eq(connectionId), any())).thenReturn(data);
        when(mcp.execute(eq(WORKSPACE), eq(connectionId), any())).thenReturn(data);
        when(ollama.defaultModel()).thenReturn(MODEL);
        when(ollama.generate(any(), eq(MODEL), any(), any())).thenReturn(
            new ModelProvider.Completion("""
                {"query":null,"clarification":"Which calendar year should I use?"}
                """, 10, 3),
            new ModelProvider.Completion("""
                {"query":{"version":"1.0","source":"orders","operation":"COUNT"},"clarification":null}
                """, 12, 8));

        var clarification = chat(admin, conversation, connectionId, "How many orders recently?");
        assertThat(clarification.path("queryId").isNull()).isTrue();
        assertThat(clarification.path("clarification").asText()).isEqualTo("Which calendar year should I use?");
        var answer = chat(admin, conversation, connectionId, "Use 2025.");
        String queryId = answer.path("queryId").textValue();
        assertThat(queryId).isNotBlank();
        assertThat(answer.path("result").path("rows").get(0).path("count").asInt()).isEqualTo(30);
        assertThat(answer.path("result").path("nativeQuery").asText()).isEqualTo("SELECT COUNT(*)");

        var calls = inOrder(session);
        calls.verify(session).validate(eq(connectionId), any(Uql.class));
        calls.verify(session).execute(eq(connectionId), any(Uql.class));
        var prompts = ArgumentCaptor.forClass(Prompt.class);
        verify(ollama, times(2)).generate(prompts.capture(), eq(MODEL), any(), any());
        assertThat(prompts.getValue().getUserMessage().getText()).contains(
            "Which calendar year should I use?", "How many orders recently?", "Order volume").doesNotContain(dbPassword);

        var history = json(request("GET", "/queries/history", null, admin), 200);
        assertThat(history.size()).isEqualTo(1);
        assertThat(history.get(0).path("id").asText()).isEqualTo(queryId);
        assertThat(json(request("GET", "/conversations/" + conversation, null, admin), 200)
            .path("messages").size()).isEqualTo(4);
        assertThat(request("POST", "/queries/" + queryId + "/save", null, admin).statusCode()).isEqualTo(201);

        var report = json(request("POST", "/reports/generate", Map.of("queryId", queryId, "format", "CSV"), admin), 201);
        var download = request("GET", "/reports/" + report.path("id").asText() + "/download", null, admin);
        assertThat(download.statusCode()).isEqualTo(200);
        assertThat(download.headers().firstValue("Content-Type")).hasValueSatisfying(value -> assertThat(value).startsWith("text/csv"));
        assertThat(download.body()).contains("count", "30");
    }

    private JsonNode chat(String accessToken, String conversationId, String connectionId, String question) throws Exception {
        var response = send("POST", "/chat/stream",
            Map.of("conversationId", conversationId, "connectionId", connectionId, "question", question),
            accessToken, "Accept", "text/event-stream");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("event:progress", "event:result").doesNotContain("event:failure");
        int resultEvent = response.body().indexOf("event:result");
        String data = response.body().substring(resultEvent).lines().filter(line -> line.startsWith("data:"))
            .findFirst().orElseThrow();
        return mapper.readTree(data.substring("data:".length()));
    }

    private JsonNode json(HttpResponse<String> response, int expectedStatus) throws Exception {
        assertThat(response.statusCode()).isEqualTo(expectedStatus);
        return mapper.readTree(response.body());
    }

    private HttpResponse<String> request(String method, String path, Map<String, Object> data, String token) throws Exception {
        return send(method, path, data, token, "Accept", "application/json");
    }

    private HttpResponse<String> send(String method, String path, Map<String, Object> data, String token,
                                      String header, String value) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1" + path))
            .timeout(Duration.ofSeconds(12)).header(header, value);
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

    private static String cookie(HttpResponse<?> response) {
        return response.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
    }

    private static String randomSecret() {
        var value = new byte[32];
        new SecureRandom().nextBytes(value);
        return Base64.getEncoder().encodeToString(value);
    }
}
