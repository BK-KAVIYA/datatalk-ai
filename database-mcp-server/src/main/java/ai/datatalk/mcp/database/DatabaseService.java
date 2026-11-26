package ai.datatalk.mcp.database;

import ai.datatalk.shared.ConnectionConfig;
import ai.datatalk.shared.QueryResult;
import ai.datatalk.shared.Schema;
import ai.datatalk.shared.Uql;
import io.micrometer.core.instrument.MeterRegistry;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;

@Service
public class DatabaseService {
    private final MongoTemplate metadata;
    private final ConnectionPools pools;
    private final QueryValidator validator;
    private final MeterRegistry metrics;

    DatabaseService(MongoTemplate metadata, ConnectionPools pools, QueryValidator validator, MeterRegistry metrics) {
        this.metadata = metadata;
        this.pools = pools;
        this.validator = validator;
        this.metrics = metrics;
    }

    public record ConnectionSummary(String id, String name, ConnectionConfig.DatabaseType type, boolean enabled) {}

    public List<ConnectionSummary> list(String workspace) {
        return metadata.find(Query.query(Criteria.where("workspaceId").is(workspace)).limit(100),
                        ConnectionConfig.class, "connections").stream()
                .map(config -> new ConnectionSummary(config.id(), config.name(), config.type(), config.enabled()))
                .toList();
    }

    public Map<String, Object> capabilities(String workspace, String connection) {
        return pools.capabilities(resolve(workspace, connection).type());
    }

    public Schema schema(String workspace, String connection, boolean refresh) {
        ConnectionConfig config = resolve(workspace, connection);
        return pools.use(config, pool -> relationships(config, pool.schema(refresh)));
    }

    public Schema.Entity describe(String workspace, String connection, String entity) {
        return schema(workspace, connection, false).entities().stream()
                .filter(candidate -> candidate.name().equals(entity))
                .findFirst().orElseThrow(() -> DatabaseFailure.invalid("The requested entity is unavailable."));
    }

    public void validate(String workspace, String connection, Uql query) {
        withPlan(workspace, connection, query, (pool, plan) -> null);
    }

    public String explain(String workspace, String connection, Uql query) {
        return withPlan(workspace, connection, query, (pool, plan) -> pool.session().explain(plan));
    }

    public QueryResult execute(String workspace, String connection, Uql query) {
        long start = System.nanoTime();
        try {
            return withPlan(workspace, connection, query, (pool, plan) -> pool.session().execute(plan));
        } finally {
            metrics.timer("datatalk.database.query").record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
        }
    }

    public void test(String workspace, ConnectionConfig config) {
        if (config == null || !workspace.equals(config.workspaceId()) ||
                config.id() == null || !config.id().matches("[A-Za-z0-9_-]{1,96}")) {
            throw new DatabaseFailure("INVALID_CONNECTION", "The connection draft has an invalid workspace or identifier.");
        }
        pools.test(config);
    }

    public void invalidate(String workspace, String connection) {
        pools.invalidate(workspace, connection);
    }

    public QueryResult count(String workspace, String connection, String entity, List<Uql.Filter> filters) {
        return execute(workspace, connection, new Uql("1.0", entity, Uql.Operation.COUNT, null, null, null,
                filters, null, 1, 0, null, null, null));
    }

    public Object statistics(String workspace, String connection, String entity, String field) {
        Schema.Field column = describe(workspace, connection, entity).fields().stream()
                .filter(candidate -> candidate.name().equals(field))
                .findFirst().orElseThrow(() -> DatabaseFailure.invalid("The requested field is unavailable."));
        if (List.of("INTEGER", "DECIMAL", "NUMBER").contains(column.dataType())) {
            return execute(workspace, connection, new Uql("1.0", entity, Uql.Operation.AGGREGATE, null, null,
                    List.of(new Uql.Metric(field, Uql.Function.COUNT, "nonNull"),
                            new Uql.Metric(field, Uql.Function.MIN, "minimum"),
                            new Uql.Metric(field, Uql.Function.MAX, "maximum"),
                            new Uql.Metric(field, Uql.Function.AVG, "average")), null, null,
                    1, 0, null, null, null));
        }
        var nonNull = count(workspace, connection, entity, List.of(new Uql.Filter(field, Uql.Operator.IS_NOT_NULL, null)));
        return Map.of("field", column, "nonNull", nonNull.rows().getFirst().get("count"));
    }

    public List<Document> businessMetrics(String workspace, String connection) {
        resolve(workspace, connection);
        Query query = Query.query(Criteria.where("workspaceId").is(workspace).and("connectionId").is(connection))
                .limit(100);
        query.fields().include("name", "displayName", "source", "formula", "unit", "aliases").exclude("_id");
        return metadata.find(query, Document.class, "businessMetrics");
    }

    private ConnectionConfig resolve(String workspace, String connection) {
        var query = Query.query(Criteria.where("_id").is(connection).and("workspaceId").is(workspace).and("enabled").is(true));
        ConnectionConfig config = metadata.findOne(query, ConnectionConfig.class, "connections");
        if (config == null) {
            throw new DatabaseFailure("CONNECTION_UNAVAILABLE", "The requested active connection is unavailable in this workspace.");
        }
        return config;
    }

    private Schema relationships(ConnectionConfig config, Schema schema) {
        if (config.type() != ConnectionConfig.DatabaseType.MONGODB) {
            return schema;
        }
        var query = Query.query(Criteria.where("workspaceId").is(config.workspaceId()).and("connectionId").is(config.id()))
                .limit(128);
        var configured = metadata.find(query, Document.class, "database_relationships");
        if (configured.isEmpty()) {
            return schema;
        }
        var updated = schema.entities().stream().map(entity -> {
            var approved = configured.stream().filter(doc -> entity.name().equals(doc.getString("entity")) &&
                            doc.get("field") instanceof String && doc.get("targetEntity") instanceof String &&
                            doc.get("targetField") instanceof String)
                    .map(doc -> new Schema.Relationship(doc.getString("field"), doc.getString("targetEntity"),
                            doc.getString("targetField"))).toList();
            return new Schema.Entity(entity.name(), entity.entityType(), entity.fields(),
                    SchemaPolicy.visibleRelationships(config, approved), entity.metadata());
        }).toList();
        return new Schema(schema.connectionId(), updated);
    }

    private <T> T withPlan(String workspace, String connection, Uql query,
                           BiFunction<ConnectionPools.Pool, ValidatedQuery, T> operation) {
        ConnectionConfig config = resolve(workspace, connection);
        return pools.use(config, pool -> operation.apply(pool,
                validator.validate(relationships(config, pool.schema(false)), query)));
    }
}
