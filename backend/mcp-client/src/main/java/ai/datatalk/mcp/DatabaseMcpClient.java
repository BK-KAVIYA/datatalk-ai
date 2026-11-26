package ai.datatalk.mcp;

import ai.datatalk.shared.ConnectionConfig;
import ai.datatalk.shared.QueryResult;
import ai.datatalk.shared.Schema;
import ai.datatalk.shared.Uql;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.Function;

@Component
public class DatabaseMcpClient {
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};
    private final ObjectMapper mapper;
    private final URI base;
    private final String endpoint;
    private final String serviceCredential;
    private final Duration timeout;
    private final RestClient internal;

    public DatabaseMcpClient(ObjectMapper mapper,
                             @Value("${MCP_SERVER_URL:http://localhost:8081/mcp}") URI url,
                             @Value("${MCP_SERVICE_CREDENTIAL}") String serviceCredential,
                             @Value("${MCP_REQUEST_TIMEOUT_SECONDS:45}") long timeoutSeconds) {
        this.mapper = mapper.copy().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        if (!List.of("http", "https").contains(url.getScheme()) || url.getUserInfo() != null
            || url.getHost() == null || url.getQuery() != null || url.getFragment() != null) {
            throw new IllegalArgumentException("MCP_SERVER_URL must be an HTTP(S) endpoint");
        }
        base = URI.create(url.getScheme() + "://" + url.getRawAuthority());
        endpoint = url.getRawPath().isBlank() || url.getRawPath().equals("/") ? "/mcp" : url.getRawPath();
        this.serviceCredential = serviceCredential;
        timeout = Duration.ofSeconds(timeoutSeconds);
        var requestFactory = new org.springframework.http.client.JdkClientHttpRequestFactory(
            java.net.http.HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
        requestFactory.setReadTimeout(timeout);
        internal = RestClient.builder().baseUrl(base.toString()).requestFactory(requestFactory)
            .defaultHeaders(headers -> headers.setBearerAuth(serviceCredential)).build();
    }

    public <T> T withSession(String workspaceId, Function<Session, T> action) {
        var transport = HttpClientStreamableHttpTransport.builder(base.toString())
            .endpoint(endpoint)
            .connectTimeout(Duration.ofSeconds(5))
            .openConnectionOnStartup(false)
            .customizeRequest(request -> request
                .header("Authorization", "Bearer " + serviceCredential)
                .header("X-DataTalk-Workspace", workspaceId))
            .build();
        try (McpSyncClient client = McpClient.sync(transport)
            .requestTimeout(timeout).initializationTimeout(Duration.ofSeconds(8)).build()) {
            try {
                client.initialize();
            } catch (RuntimeException exception) {
                throw transportFailure();
            }
            return action.apply(new Session(client));
        }
    }

    public Schema discover(String workspaceId, String connectionId, boolean refresh) {
        return withSession(workspaceId, session -> session.discover(connectionId, refresh));
    }

    public QueryResult execute(String workspaceId, String connectionId, Uql query) {
        return withSession(workspaceId, session -> session.execute(connectionId, query));
    }

    public void validate(String workspaceId, String connectionId, Uql query) {
        withSession(workspaceId, session -> {
            session.validate(connectionId, query);
            return null;
        });
    }

    public List<String> tools(String workspaceId) {
        return withSession(workspaceId, Session::tools);
    }

    public Map<String, Object> capabilities(String workspaceId, String connectionId) {
        return withSession(workspaceId, session -> mapper.convertValue(session.call("get_database_capabilities",
            Map.of("connectionId", connectionId), JsonNode.class), MAP));
    }

    public Map<String, Object> test(String workspaceId, ConnectionConfig config) {
        try {
            return internal.post().uri("/internal/connections/test")
                .header("X-DataTalk-Workspace", workspaceId)
                .body(config).retrieve().body(new org.springframework.core.ParameterizedTypeReference<>() {});
        } catch (RuntimeException exception) {
            throw unavailable();
        }
    }

    public void invalidate(String workspaceId, String connectionId) {
        try {
            internal.delete().uri("/internal/connections/{id}", connectionId)
                .header("X-DataTalk-Workspace", workspaceId).retrieve().toBodilessEntity();
        } catch (RuntimeException exception) {
            throw unavailable();
        }
    }

    private static McpGatewayException unavailable() {
        return new McpGatewayException("MCP_UNAVAILABLE", "The database service is unavailable or timed out.");
    }

    private static McpGatewayException transportFailure() {
        if (Thread.currentThread().isInterrupted()) {
            throw new CancellationException("Query cancelled");
        }
        return unavailable();
    }

    public final class Session {
        private final McpSyncClient client;

        private Session(McpSyncClient client) {
            this.client = client;
        }

        public Schema discover(String connectionId, boolean refresh) {
            return call("discover_schema", Map.of("connectionId", connectionId, "refresh", refresh), Schema.class);
        }

        public List<BusinessMetric> businessMetrics(String connectionId) {
            return call("get_business_metrics", Map.of("connectionId", connectionId), BusinessMetrics.class).metrics();
        }

        public void validate(String connectionId, Uql query) {
            JsonNode response = call("validate_query", queryArguments(connectionId, query), JsonNode.class);
            if (!response.path("valid").asBoolean(false)) {
                throw new McpGatewayException("INVALID_QUERY", "The query plan did not pass database validation.");
            }
        }

        public QueryResult execute(String connectionId, Uql query) {
            return call("execute_query", queryArguments(connectionId, query), QueryResult.class);
        }

        private List<String> tools() {
            try {
                return client.listTools().tools().stream().map(Tool::name).toList();
            } catch (RuntimeException exception) {
                throw transportFailure();
            }
        }

        private Map<String, Object> queryArguments(String connectionId, Uql query) {
            return Map.of("connectionId", connectionId, "query", mapper.convertValue(query, MAP));
        }

        private <T> T call(String name, Map<String, Object> arguments, Class<T> type) {
            CallToolResult response;
            try {
                response = client.callTool(new CallToolRequest(name, arguments));
            } catch (RuntimeException exception) {
                throw transportFailure();
            }
            if (Boolean.TRUE.equals(response.isError())) {
                throw rejection(name, response.structuredContent());
            }
            try {
                if (response.structuredContent() != null) {
                    return mapper.convertValue(response.structuredContent(), type);
                }
                if (response.content().size() == 1 && response.content().getFirst() instanceof TextContent text) {
                    return mapper.readValue(text.text(), type);
                }
            } catch (IllegalArgumentException | java.io.IOException exception) {
                throw unavailable();
            }
            throw unavailable();
        }

        private McpGatewayException rejection(String tool, Object content) {
            JsonNode details = mapper.valueToTree(content);
            String code = details.path("code").asText();
            return switch (code) {
                case "CONNECTION_UNAVAILABLE", "CONNECTION_NOT_FOUND", "FORBIDDEN" ->
                    new McpGatewayException("CONNECTION_NOT_FOUND", "The selected database connection is unavailable.");
                case "QUERY_TIMEOUT" ->
                    new McpGatewayException("QUERY_TIMEOUT", "The database query timed out. Try a narrower question.");
                case "INVALID_QUERY", "UNSUPPORTED_QUERY" ->
                    new McpGatewayException("INVALID_QUERY", details.path("message")
                        .asText("The query plan did not pass database validation."));
                case "INVALID_ARGUMENTS" -> tool.equals("validate_query")
                    ? new McpGatewayException("INVALID_QUERY", "The query plan did not pass database validation.")
                    : new McpGatewayException("DATABASE_ERROR", "The database service could not complete the request.");
                case "DATABASE_BUSY", "DATABASE_HOST_FORBIDDEN", "DATABASE_AUTH_FAILED", "RESPONSE_TOO_LARGE" ->
                    new McpGatewayException(code, details.path("message").asText("The database service could not complete the request."));
                default -> new McpGatewayException("DATABASE_ERROR", "The database service could not complete the request.");
            };
        }
    }

    public record BusinessMetric(String name, String displayName, String source, String formula,
                                 String unit, List<String> aliases) {
        public BusinessMetric {
            aliases = aliases == null ? List.of() : List.copyOf(aliases);
        }
    }

    private record BusinessMetrics(List<BusinessMetric> metrics) {}
}
