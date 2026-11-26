package ai.datatalk.mcp;

import ai.datatalk.shared.ConnectionConfig;
import ai.datatalk.shared.CredentialCipher;
import ai.datatalk.shared.QueryResult;
import ai.datatalk.shared.Schema;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.MongoCommandException;
import com.mongodb.client.MongoClients;
import com.mongodb.client.model.IndexOptions;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import org.bson.Document;
import org.bson.types.Decimal128;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class McpDatabaseIntegrationTest {
    private static final String WORKSPACE = "workspace-a";
    private static final String SECRET = "test-service-key-for-MCP-0123456789";
    private static final String ENCRYPTION_KEY = "cmVwcm9kdWNpYmxlLWtleS1mb3ItdGVzdHMtb25seSE=";
    private static final String READER_PASSWORD = "fixture-reader-password";
    private static final String MONGO_ADMIN = "fixture_admin";
    private static final String MONGO_PASSWORD = "fixture-admin-password";
    private static final String READER = "analytics_reader";

    @Container
    static final GenericContainer<?> mongo = new GenericContainer<>(DockerImageName.parse("mongo:8.0"))
            .withEnv("MONGO_INITDB_ROOT_USERNAME", MONGO_ADMIN)
            .withEnv("MONGO_INITDB_ROOT_PASSWORD", MONGO_PASSWORD)
            .withExposedPorts(27017);

    @Container
    static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("sales").withPassword("fixture-root-password");

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        registry.add("spring.data.mongodb.uri", () -> mongoUri(MONGO_ADMIN, MONGO_PASSWORD, "metadata", "admin"));
        registry.add("datatalk.mcp.service-credential", () -> SECRET);
        registry.add("datatalk.mcp.encryption-key", () -> ENCRYPTION_KEY);
        registry.add("datatalk.mcp.allowed-hosts", () -> mongo.getHost() + "," + mysql.getHost());
    }

    @LocalServerPort
    int port;

    @Autowired
    ObjectMapper mapper;

    @BeforeAll
    static void fixture(@Autowired MongoTemplate metadata) throws Exception {
        var script = """
                CREATE TABLE sales.customers (id BIGINT PRIMARY KEY, name VARCHAR(80));
                CREATE TABLE sales.orders (id BIGINT PRIMARY KEY, customer_id BIGINT,
                  value DECIMAL(12,2) COMMENT 'Value in reporting currency',
                  internal_note VARCHAR(100) COMMENT 'Private fixture note',
                  INDEX ix_customer_value (customer_id, value), INDEX ix_private_note (customer_id, internal_note),
                  FOREIGN KEY (customer_id) REFERENCES customers(id));
                INSERT INTO sales.customers VALUES (1, 'Acme'), (2, 'Bravo');
                INSERT INTO sales.orders VALUES (1, 1, 12.50, 'hidden'), (2, 1, 2.50, NULL), (3, 2, 6.25, NULL);
                CREATE USER 'analytics_reader'@'%%' IDENTIFIED BY '%s';
                GRANT SELECT, SHOW VIEW ON sales.* TO 'analytics_reader'@'%%';
                """.formatted(READER_PASSWORD);
        var setup = mysql.execInContainer("mysql", "-uroot", "-p" + mysql.getPassword(), "-e", script);
        assertThat(setup.getExitCode()).withFailMessage(setup.getStderr()).isZero();

        try (var client = MongoClients.create(mongoUri(MONGO_ADMIN, MONGO_PASSWORD, "sales", "admin"))) {
            var db = client.getDatabase("sales");
            db.getCollection("customers").insertMany(List.of(
                    new Document("_id", 1).append("name", "Acme"),
                    new Document("_id", 2).append("name", "Bravo")));
            var orders = db.getCollection("orders");
            orders.insertMany(List.of(
                    new Document("customerId", 1).append("value", decimal("12.50"))
                            .append("shipping", new Document("city", "Colombo")).append("internal_note", "hidden"),
                    new Document("customerId", 1).append("value", decimal("2.50")),
                    new Document("customerId", 2).append("value", decimal("6.25"))));
            orders.createIndex(new Document("customerId", 1).append("value", -1), new IndexOptions().name("ix_customer_value"));
            orders.createIndex(new Document("customerId", 1).append("internal_note", 1), new IndexOptions().name("ix_private_note"));
            orders.createIndex(new Document("value", 1), new IndexOptions().name("ix_private_partial")
                    .partialFilterExpression(new Document("internal_note", new Document("$exists", true))));
            db.getCollection("policy_shapes").insertOne(new Document("_id", 1).append("detail", "visible"));
            db.runCommand(new Document("createUser", READER).append("pwd", READER_PASSWORD)
                    .append("roles", List.of(new Document("role", "read").append("db", "sales"))));
        }
        var cipher = new CredentialCipher(ENCRYPTION_KEY);
        metadata.save(config("mysql", ConnectionConfig.DatabaseType.MYSQL, mysql.getHost(),
                mysql.getMappedPort(3306), cipher.encrypt(WORKSPACE, "mysql", READER_PASSWORD), "REQUIRED"), "connections");
        metadata.save(config("mongo", ConnectionConfig.DatabaseType.MONGODB, mongo.getHost(),
                mongo.getMappedPort(27017), cipher.encrypt(WORKSPACE, "mongo", READER_PASSWORD), "DISABLED"), "connections");
        metadata.save(new Document("workspaceId", WORKSPACE).append("connectionId", "mongo").append("entity", "orders")
                .append("field", "customerId").append("targetEntity", "customers").append("targetField", "_id"),
                "database_relationships");
    }

    @Test
    void negotiatesMcpAndQueriesMySqlRelationships() {
        try (var client = client(WORKSPACE)) {
            assertThat(client.initialize().serverInfo().name()).isEqualTo("datatalk-database");
            assertThat(client.listTools().tools()).extracting(McpSchema.Tool::name)
                    .containsExactlyInAnyOrder("list_connections", "get_database_capabilities", "list_entities",
                            "describe_entity", "discover_schema", "get_relationships", "get_field_statistics",
                            "validate_query", "execute_query", "explain_query", "count_records", "get_business_metrics");
            Schema schema = convert(call(client, "discover_schema", Map.of("connectionId", "mysql")), Schema.class);
            Schema.Entity orders = schema.entities().stream()
                    .filter(entity -> entity.name().equals("orders")).findFirst().orElseThrow();
            assertThat(orders.fields()).extracting(Schema.Field::name).doesNotContain("internal_note");
            assertThat(orders.relationships()).contains(new Schema.Relationship("customer_id", "customers", "id"));
            assertThat(orders.metadata().primaryKey()).containsExactly("id");
            assertThat(orders.metadata().indexes()).contains(new Schema.Index("ix_customer_value",
                    List.of("customer_id", "value"), false));
            assertThat(orders.metadata().indexes()).extracting(Schema.Index::name).doesNotContain("ix_private_note");
            assertThat(orders.metadata().fieldDescriptions()).containsExactlyEntriesOf(Map.of("value", "Value in reporting currency"));

            var args = Map.<String, Object>of("connectionId", "mysql", "query", aggregate("customer_id", "id"));
            assertThat(call(client, "validate_query", args).structuredContent())
                    .isEqualTo(Map.of("valid", true));
            QueryResult result = convert(call(client, "execute_query", args), QueryResult.class);
            assertTotals(result);
            assertThat(result.nativeQuery()).contains("INNER JOIN", "LIMIT ?");
        }
    }

    @Test
    void discoversMongoNestedFieldsAndRunsApprovedLookup() {
        try (var client = client(WORKSPACE)) {
            client.initialize();
            Schema schema = convert(call(client, "discover_schema", Map.of("connectionId", "mongo", "refresh", true)),
                    Schema.class);
            Schema.Entity orders = schema.entities().stream().filter(entity -> entity.name().equals("orders"))
                    .findFirst().orElseThrow();
            assertThat(orders.fields()).contains(new Schema.Field("shipping.city", "STRING", true));
            assertThat(orders.metadata().primaryKey()).containsExactly("_id");
            assertThat(orders.metadata().indexes()).contains(new Schema.Index("_id_", List.of("_id"), true),
                    new Schema.Index("ix_customer_value", List.of("customerId", "value"), false));
            assertThat(orders.metadata().indexes()).extracting(Schema.Index::name)
                    .doesNotContain("ix_private_note", "ix_private_partial");
            assertThat(orders.metadata().fieldOccurrences()).containsEntry("shipping.city", 1.0 / 3)
                    .containsEntry("customerId", 1.0).doesNotContainKey("internal_note");
            var args = Map.<String, Object>of("connectionId", "mongo", "query", aggregate("customerId", "_id"));
            QueryResult result = convert(call(client, "execute_query", args), QueryResult.class);
            assertTotals(result);
            assertThat(result.nativeQuery()).contains("$lookup");
            var inaccessible = client.callTool(new McpSchema.CallToolRequest("execute_query", Map.of(
                    "connectionId", "mongo", "query", Map.of("version", "1.0", "source", "orders",
                            "operation", "SELECT", "fields", List.of("internal_note")))));
            assertThat(inaccessible.isError()).isTrue();

            var filter = Map.of("field", "shipping.city", "operator", "EQ", "value", "Colombo");
            var nestedQuery = Map.of("version", "1.0", "source", "orders", "operation", "FIND",
                    "fields", List.of("shipping.city"), "filters", List.of(filter));
            QueryResult nested = convert(call(client, "execute_query", Map.of("connectionId", "mongo", "query", nestedQuery)),
                    QueryResult.class);
            assertThat(nested.rows()).containsExactly(Map.of("shipping.city", "Colombo"));
        }
    }

    @Test
    void keepsUnexpectedMongoObjectsAndArrayElementsOutOfResults() {
        try (var client = client(WORKSPACE);
             var admin = MongoClients.create(mongoUri(MONGO_ADMIN, MONGO_PASSWORD, "sales", "admin"))) {
            client.initialize();
            var schema = convert(call(client, "describe_entity", Map.of("connectionId", "mongo", "entity", "policy_shapes")),
                    Schema.Entity.class);
            assertThat(schema.fields()).contains(new Schema.Field("detail", "STRING", false));

            var collection = admin.getDatabase("sales").getCollection("policy_shapes");
            collection.insertMany(List.of(new Document("_id", 2).append("detail", new Document("secret", "private")),
                    new Document("_id", 3).append("detail", List.of("visible"))));
            try {
                Map<String, Object> query = Map.of("version", "1.0", "source", "policy_shapes", "operation", "FIND",
                        "fields", List.of("_id", "detail"), "sort", List.of(Map.of("field", "_id", "direction", "ASC")));
                var result = convert(call(client, "execute_query", Map.of("connectionId", "mongo", "query", query)),
                        QueryResult.class);
                assertThat(result.rows()).extracting(row -> row.get("detail")).containsExactly("visible", null, null);

                QueryResult filtered = convert(call(client, "count_records", Map.of("connectionId", "mongo",
                        "entity", "policy_shapes", "filters", List.of(
                                Map.of("field", "detail", "operator", "EQ", "value", "visible")))), QueryResult.class);
                assertThat(filtered.rows().getFirst().get("count")).isEqualTo(1);
            } finally {
                collection.deleteMany(new Document("_id", new Document("$gt", 1)));
            }
        }
    }

    @Test
    void connectsWithRealReadOnlyAccounts() throws SQLException {
        try (var connection = DriverManager.getConnection(mysql.getJdbcUrl(), READER, READER_PASSWORD);
             var statement = connection.createStatement()) {
            assertThatThrownBy(() -> statement.executeUpdate("INSERT INTO sales.customers VALUES (4, 'fixture')"))
                    .isInstanceOfSatisfying(SQLException.class, error -> assertThat(error.getErrorCode()).isEqualTo(1142));
        }
        try (var client = MongoClients.create(mongoUri(READER, READER_PASSWORD, "sales", "sales"))) {
            var customers = client.getDatabase("sales").getCollection("customers");
            assertThatThrownBy(() -> customers.insertOne(new Document("_id", 4)))
                    .isInstanceOfSatisfying(MongoCommandException.class, error -> assertThat(error.getErrorCode()).isEqualTo(13));
        }
    }

    @Test
    void returnsStructuredMetadataStatisticsAndValidationErrors() {
        try (var client = client(WORKSPACE)) {
            client.initialize();
            var connections = mapper.valueToTree(call(client, "list_connections", Map.of()).structuredContent());
            assertThat(connections.path("connections").size()).isEqualTo(2);
            assertThat(connections.toString()).doesNotContain(READER_PASSWORD, "encryptedSecret", "username");

            var args = Map.<String, Object>of("connectionId", "mysql");
            var capabilities = mapper.valueToTree(call(client, "get_database_capabilities", args).structuredContent());
            assertThat(capabilities.path("readOnly").booleanValue()).isTrue();
            var entities = mapper.valueToTree(call(client, "list_entities", args).structuredContent());
            assertThat(entities.path("entities").size()).isEqualTo(2);
            var relationships = mapper.valueToTree(call(client, "get_relationships",
                    Map.of("connectionId", "mysql", "entity", "orders")).structuredContent());
            assertThat(relationships.path("relationships").get(0).path("targetEntity").textValue()).isEqualTo("customers");
            var metrics = mapper.valueToTree(call(client, "get_business_metrics", args).structuredContent());
            assertThat(metrics.path("metrics").isArray()).isTrue();

            QueryResult stats = convert(call(client, "get_field_statistics",
                    Map.of("connectionId", "mysql", "entity", "orders", "field", "value")), QueryResult.class);
            assertThat(stats.rows().getFirst().get("nonNull")).isEqualTo(3);
            var explained = mapper.valueToTree(call(client, "explain_query", Map.of("connectionId", "mysql",
                    "query", aggregate("customer_id", "id"))).structuredContent());
            assertThat(explained.path("nativeQuery").textValue()).contains("INNER JOIN", "LIMIT ?");

            var invalid = client.callTool(new McpSchema.CallToolRequest("execute_query", Map.of("connectionId", "mysql",
                    "query", Map.of("version", "1.0", "source", "orders", "operation", "COUNT", "limit", 10_001))));
            assertThat(invalid.isError()).isTrue();
            assertThat(mapper.valueToTree(invalid.structuredContent()).path("code").textValue()).isEqualTo("INVALID_QUERY");
        }
    }

    @Test
    void rejectsUnauthenticatedAndCrossWorkspaceRequests() throws Exception {
        var response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(baseUrl() + "/mcp")).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(401);
        try (var client = client("workspace-b")) {
            client.initialize();
            var result = client.callTool(new McpSchema.CallToolRequest("discover_schema", Map.of("connectionId", "mongo")));
            assertThat(result.isError()).isTrue();
            assertThat(result.structuredContent()).asString().contains("CONNECTION_UNAVAILABLE");
        }
    }

    private Map<String, Object> aggregate(String foreign, String targetField) {
        return Map.of("version", "1.0", "source", "orders", "operation", "AGGREGATE",
                "dimensions", List.of("customers.name"),
                "metrics", List.of(Map.of("field", "value", "function", "SUM", "alias", "total")),
                "sort", List.of(Map.of("field", "total", "direction", "DESC")),
                "joins", List.of(Map.of("field", foreign, "targetEntity", "customers", "targetField", targetField)));
    }

    private static void assertTotals(QueryResult result) {
        assertThat(result.columns()).containsExactly("customers.name", "total");
        assertThat(result.rows()).extracting(row -> row.get("customers.name")).containsExactly("Acme", "Bravo");
        assertThat(new BigDecimal(result.rows().getFirst().get("total").toString())).isEqualByComparingTo("15.00");
        assertThat(new BigDecimal(result.rows().getLast().get("total").toString())).isEqualByComparingTo("6.25");
        assertThat(result.truncated()).isFalse();
    }

    private static Decimal128 decimal(String value) {
        return new Decimal128(new BigDecimal(value));
    }

    private static McpSchema.CallToolResult call(McpSyncClient client, String name, Map<String, Object> args) {
        var result = client.callTool(new McpSchema.CallToolRequest(name, args));
        assertThat(result.isError()).withFailMessage("MCP %s returned %s", name, result.structuredContent()).isFalse();
        return result;
    }

    private <T> T convert(McpSchema.CallToolResult result, Class<T> type) {
        return mapper.convertValue(result.structuredContent(), type);
    }

    private McpSyncClient client(String workspace) {
        var transport = HttpClientStreamableHttpTransport.builder(baseUrl())
                .endpoint("/mcp")
                .customizeRequest(request -> request.header("Authorization", "Bearer " + SECRET)
                        .header(McpSecurity.WORKSPACE_HEADER, workspace))
                .build();
        return McpClient.sync(transport).requestTimeout(Duration.ofSeconds(30)).build();
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + port;
    }

    private static String mongoUri(String user, String password, String database, String authDatabase) {
        return "mongodb://%s:%s@%s:%d/%s?authSource=%s".formatted(user, password, mongo.getHost(),
                mongo.getMappedPort(27017), database, authDatabase);
    }

    private static ConnectionConfig config(String id, ConnectionConfig.DatabaseType type, String host, int port,
                                           String secret, String tls) {
        List<String> entities = type == ConnectionConfig.DatabaseType.MONGODB ? List.of("customers", "orders", "policy_shapes") :
                List.of("customers", "orders");
        return new ConnectionConfig(id, WORKSPACE, id, type, host, port, "sales", READER, secret,
                null, tls, null, 8, 10, 2, true, entities, List.of("internal_note"));
    }
}
