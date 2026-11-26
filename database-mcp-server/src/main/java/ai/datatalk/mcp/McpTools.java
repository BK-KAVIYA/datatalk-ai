package ai.datatalk.mcp;

import ai.datatalk.mcp.database.DatabaseFailure;
import ai.datatalk.mcp.database.DatabaseService;
import ai.datatalk.shared.Uql;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.transport.WebMvcStreamableServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.server.common.autoconfigure.properties.McpServerStreamableHttpProperties;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;

import static ai.datatalk.mcp.ToolSchemas.BOOLEAN;
import static ai.datatalk.mcp.ToolSchemas.FILTERS;
import static ai.datatalk.mcp.ToolSchemas.ID;
import static ai.datatalk.mcp.ToolSchemas.NAME;
import static ai.datatalk.mcp.ToolSchemas.QUERY;

@Configuration(proxyBeanMethods = false)
class McpTools {
    private static final Logger log = LoggerFactory.getLogger(McpTools.class);
    private static final Map<String, Object> CONNECTION = Map.of("connectionId", ID);
    private static final Map<String, Object> ENTITY = Map.of("connectionId", ID, "entity", NAME);
    private static final Map<String, Object> PLAN = Map.of("connectionId", ID, "query", QUERY);
    private final DatabaseService database;
    private final ObjectMapper mapper;
    private final MeterRegistry metrics;
    private final McpSettings settings;

    McpTools(DatabaseService database, ObjectMapper mapper, MeterRegistry metrics, McpSettings settings) {
        this.database = database;
        this.mapper = mapper.copy()
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                        DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS,
                        DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS);
        this.metrics = metrics;
        this.settings = settings;
    }

    @Bean
    WebMvcStreamableServerTransportProvider webMvcStreamableServerTransportProvider(
            @Qualifier("mcpServerObjectMapper") ObjectMapper objectMapper,
            McpServerStreamableHttpProperties properties
    ) {
        ObjectMapper wireMapper = objectMapper.copy().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        wireMapper.getFactory().setStreamReadConstraints(StreamReadConstraints.builder()
                .maxDocumentLength(McpSecurity.MAX_REQUEST_BYTES).maxNestingDepth(32).build());
        return WebMvcStreamableServerTransportProvider.builder()
                .jsonMapper(new JacksonMcpJsonMapper(wireMapper))
                .mcpEndpoint(properties.getMcpEndpoint())
                .keepAliveInterval(properties.getKeepAliveInterval())
                .disallowDelete(properties.isDisallowDelete())
                .contextExtractor(request -> request.attribute(McpSecurity.WORKSPACE_ATTRIBUTE)
                        .map(workspace -> McpTransportContext.create(Map.of("workspaceId", workspace)))
                        .orElse(McpTransportContext.EMPTY))
                .build();
    }

    @Bean
    List<SyncToolSpecification> databaseTools() {
        return List.of(
                tool("list_connections", "List visible database connections in the authenticated workspace.",
                        Map.of(), List.of(), (workspace, args) -> Map.of("connections", database.list(workspace))),
                tool("get_database_capabilities", "Inspect the supported read-only capabilities of this database.",
                        CONNECTION, List.of("connectionId"), (workspace, args) ->
                                database.capabilities(workspace, args.connection())),
                tool("list_entities", "List authorized tables, views or collections on an active database connection.",
                        CONNECTION, List.of("connectionId"), (workspace, args) -> Map.of("entities",
                                database.schema(workspace, args.connection(), false).entities().stream()
                                        .map(entity -> Map.of("name", entity.name(), "entityType", entity.entityType())).toList())),
                tool("describe_entity", "Get the authorized fields and relationships of one table or collection.",
                        ENTITY, List.of("connectionId", "entity"), (workspace, args) ->
                                database.describe(workspace, args.connection(), args.text("entity"))),
                tool("discover_schema", "Read the authorized schema of an active connection. Refresh to bypass the cache.",
                        Map.of("connectionId", ID, "refresh", BOOLEAN), List.of("connectionId"), (workspace, args) ->
                                database.schema(workspace, args.connection(), args.bool("refresh"))),
                tool("get_relationships", "List approved relationships from an authorized table or collection.",
                        ENTITY, List.of("connectionId", "entity"), (workspace, args) -> Map.of("relationships",
                                database.describe(workspace, args.connection(), args.text("entity")).relationships())),
                tool("get_field_statistics", "Calculate bounded statistics for an authorized scalar field.",
                        Map.of("connectionId", ID, "entity", NAME, "field", NAME), List.of("connectionId", "entity", "field"),
                        (workspace, args) -> database.statistics(workspace, args.connection(),
                                args.text("entity"), args.text("field"))),
                tool("validate_query", "Validate a structured UQL plan against the authorized database schema.",
                        PLAN, List.of("connectionId", "query"), (workspace, args) -> {
                            database.validate(workspace, args.connection(), args.query());
                            return Map.of("valid", true);
                        }),
                tool("execute_query", "Execute a validated, bounded, read-only UQL plan and return real database rows.",
                        PLAN, List.of("connectionId", "query"), (workspace, args) ->
                                database.execute(workspace, args.connection(), args.query())),
                tool("explain_query", "Show the safely compiled native query with filter values redacted.",
                        PLAN, List.of("connectionId", "query"), (workspace, args) -> Map.of("nativeQuery",
                                database.explain(workspace, args.connection(), args.query()))),
                tool("count_records", "Count matching records within an authorized table or collection.",
                        Map.of("connectionId", ID, "entity", NAME, "filters", FILTERS), List.of("connectionId", "entity"),
                        (workspace, args) -> database.count(workspace, args.connection(), args.text("entity"), args.filters())),
                tool("get_business_metrics", "List configured business metric definitions for an active connection.",
                        CONNECTION, List.of("connectionId"), (workspace, args) -> Map.of("metrics",
                                database.businessMetrics(workspace, args.connection())))
        );
    }

    private SyncToolSpecification tool(
            String name, String description, Map<String, Object> properties, List<String> required,
            BiFunction<String, Args, Object> action
    ) {
        var schema = new McpSchema.JsonSchema("object", properties, required, false, null, null);
        var definition = McpSchema.Tool.builder().name(name).description(description).inputSchema(schema)
                .annotations(new McpSchema.ToolAnnotations(null, true, false, true, false, null)).build();
        return SyncToolSpecification.builder().tool(definition).callHandler((exchange, request) -> {
            long start = System.nanoTime();
            String workspace = (String) exchange.transportContext().get("workspaceId");
            boolean success = false;
            Map<String, Object> args = Objects.requireNonNullElseGet(request.arguments(), Map::of);
            try {
                if (workspace == null) {
                    throw new DatabaseFailure("UNAUTHORIZED", "An authenticated workspace is required.");
                }
                if (!properties.keySet().containsAll(args.keySet()) || !args.keySet().containsAll(required)) {
                    throw new DatabaseFailure("INVALID_ARGUMENTS", "The tool arguments are incomplete or contain unsupported fields.");
                }
                var response = result(action.apply(workspace, new Args(args)), false);
                success = !Boolean.TRUE.equals(response.isError());
                return response;
            } catch (DatabaseFailure failure) {
                return error(failure.code(), failure.getMessage());
            } catch (IllegalArgumentException failure) {
                return error("INVALID_ARGUMENTS", "The supplied tool arguments could not be parsed.");
            } catch (RuntimeException failure) {
                log.warn("event=tool_failure tool={} type={}", name, failure.getClass().getSimpleName());
                return error("DATABASE_OPERATION_FAILED", "The database operation could not be completed.");
            } finally {
                long elapsed = System.nanoTime() - start;
                metrics.timer("datatalk.mcp.tool", "name", name, "success", String.valueOf(success))
                        .record(elapsed, TimeUnit.NANOSECONDS);
                Object id = args.get("connectionId");
                String connection = id instanceof String text && text.matches("[A-Za-z0-9_-]{1,96}") ? text : "-";
                log.info("event=mcp_tool tool={} workspace={} connection={} success={} durationMs={}",
                        name, workspace, connection, success, TimeUnit.NANOSECONDS.toMillis(elapsed));
            }
        }).build();
    }

    private McpSchema.CallToolResult result(Object payload, boolean isError) {
        try {
            String json = mapper.writeValueAsString(payload);
            var result = McpSchema.CallToolResult.builder().structuredContent(payload).addTextContent(json)
                    .isError(isError).build();
            if (mapper.writeValueAsBytes(result).length > settings.maxResponseBytes() - 256) {
                return error("RESPONSE_TOO_LARGE", "Narrow the connection's accessible entities or reduce the result limit.");
            }
            return result;
        } catch (JsonProcessingException failure) {
            throw new DatabaseFailure("RESULT_SERIALIZATION_FAILED", "The tool response could not be serialized.");
        }
    }

    private McpSchema.CallToolResult error(String code, String message) {
        return result(Map.of("code", code, "message", message), true);
    }

    private final class Args {
        private final Map<String, Object> args;

        private Args(Map<String, Object> args) {
            this.args = args;
        }

        String connection() {
            String value = text("connectionId");
            if (!value.matches("[A-Za-z0-9_-]{1,96}")) {
                throw DatabaseFailure.invalid("Specify a valid connection identifier.");
            }
            return value;
        }

        String text(String key) {
            if (args.get(key) instanceof String text && !text.isBlank() && text.length() <= 256) {
                return text;
            }
            throw new DatabaseFailure("INVALID_ARGUMENTS", "Supply a valid " + key + " argument.");
        }

        boolean bool(String key) {
            if (!args.containsKey(key)) {
                return false;
            }
            if (args.get(key) instanceof Boolean value) {
                return value;
            }
            throw new DatabaseFailure("INVALID_ARGUMENTS", "Supply a boolean " + key + " argument.");
        }

        Uql query() {
            if (!(args.get("query") instanceof Map<?, ?> value)) {
                throw DatabaseFailure.invalid("Supply a structured UQL query object.");
            }
            try {
                return mapper.convertValue(value, Uql.class);
            } catch (IllegalArgumentException failure) {
                throw DatabaseFailure.invalid("The structured query does not match UQL version 1.0.");
            }
        }

        List<Uql.Filter> filters() {
            if (!args.containsKey("filters")) {
                return List.of();
            }
            if (!(args.get("filters") instanceof List<?> filters)) {
                throw DatabaseFailure.invalid("Supply an array of filters.");
            }
            return mapper.convertValue(filters, new TypeReference<>() {});
        }
    }
}
