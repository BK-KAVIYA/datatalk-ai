package ai.datatalk.mcp.database;

import ai.datatalk.mcp.McpSettings;
import ai.datatalk.shared.ConnectionConfig;
import ai.datatalk.shared.QueryResult;
import ai.datatalk.shared.Schema;
import ai.datatalk.shared.Uql;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCommandException;
import com.mongodb.MongoException;
import com.mongodb.MongoExecutionTimeoutException;
import com.mongodb.MongoSecurityException;
import com.mongodb.MongoTimeoutException;
import com.mongodb.ServerAddress;
import com.mongodb.connection.ClusterConnectionMode;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.MongoCredential;
import org.bson.Document;
import org.bson.types.Decimal128;
import org.bson.types.ObjectId;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

@Component
class MongoDatabaseAdapter implements DatabaseAdapter {
    private final McpSettings settings;
    private final ObjectMapper mapper;
    private final MongoCompiler compiler = new MongoCompiler();

    MongoDatabaseAdapter(McpSettings settings, ObjectMapper mapper) {
        this.settings = settings;
        this.mapper = mapper;
    }

    @Override
    public ConnectionConfig.DatabaseType type() {
        return ConnectionConfig.DatabaseType.MONGODB;
    }

    @Override
    public Session open(ConnectionConfig config, String secret) {
        int connectSeconds = Math.clamp(config.connectTimeoutSeconds(), 1, 30);
        var builder = MongoClientSettings.builder();
        if (config.host() == null) {
            builder.applyConnectionString(new ConnectionString(secret));
        } else {
            builder.applyToClusterSettings(cluster -> {
                cluster.hosts(List.of(new ServerAddress(config.host(), config.port())));
                if (config.replicaSet() != null && !config.replicaSet().isBlank()) {
                    cluster.requiredReplicaSetName(config.replicaSet());
                }
            });
            String tls = config.tlsMode() == null || config.tlsMode().isBlank() ?
                    "VERIFY_IDENTITY" : config.tlsMode().toUpperCase(Locale.ROOT);
            if (!Set.of("DISABLED", "REQUIRED", "VERIFY_IDENTITY").contains(tls)) {
                throw new DatabaseFailure("INVALID_CONNECTION", "Select a supported MongoDB TLS mode.");
            }
            builder.applyToSslSettings(ssl -> ssl.enabled(!tls.equals("DISABLED")));
            if (config.username() != null && !config.username().isBlank()) {
                String authDatabase = config.authDatabase() == null || config.authDatabase().isBlank() ?
                        config.database() : config.authDatabase();
                builder.credential(MongoCredential.createCredential(config.username(), authDatabase, secret.toCharArray()));
            }
        }
        builder.applicationName("datatalk-database")
                .retryReads(false)
                .retryWrites(false)
                .applyToClusterSettings(cluster -> cluster.mode(ClusterConnectionMode.SINGLE)
                        .serverSelectionTimeout(connectSeconds, TimeUnit.SECONDS))
                .applyToSocketSettings(socket -> socket.connectTimeout(connectSeconds, TimeUnit.SECONDS)
                        .readTimeout(settings.timeout(config.queryTimeoutSeconds()), TimeUnit.SECONDS))
                .applyToConnectionPoolSettings(pool -> pool.minSize(0)
                        .maxSize(Math.clamp(config.maxPoolSize(), 1, 12))
                        .maxConnectionIdleTime(60, TimeUnit.SECONDS)
                        .maxWaitTime(connectSeconds, TimeUnit.SECONDS));
        return new MongoSession(config, MongoClients.create(builder.build()));
    }

    @Override
    public Map<String, Object> capabilities() {
        return Map.of("databaseType", type(), "readOnly", true, "relationalJoins", false,
                "lookups", true, "dateGrouping", true, "nestedFields", true, "maxRows", settings.maxRows());
    }

    private final class MongoSession implements Session {
        private final ConnectionConfig config;
        private final MongoClient client;
        private final MongoDatabase database;
        private final int timeout;

        MongoSession(ConnectionConfig config, MongoClient client) {
            this.config = config;
            this.client = client;
            this.database = client.getDatabase(config.database());
            this.timeout = settings.timeout(config.queryTimeoutSeconds());
        }

        @Override
        public void test() {
            try {
                database.runCommand(new Document("ping", 1));
            } catch (MongoException error) {
                throw failure(error);
            }
        }

        @Override
        public Schema discover() {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout);
            try {
                List<Schema.Entity> entities = new ArrayList<>();
                try (var names = database.listCollectionNames().maxTime(timeout, TimeUnit.SECONDS).iterator()) {
                    while (entities.size() < 128 && names.hasNext()) {
                        String name = names.next();
                        if (SchemaPolicy.allowsEntity(config, name) && !name.startsWith("$") && name.length() <= 100) {
                            entities.add(entity(database.getCollection(name), name, deadline));
                        }
                    }
                }
                return new Schema(config.id(), List.copyOf(entities));
            } catch (MongoException error) {
                throw failure(error);
            }
        }

        private Schema.Entity entity(MongoCollection<Document> collection, String name, long deadline) {
            var sample = sample(collection, deadline);
            var visible = sample.fields().stream().map(Schema.Field::name).collect(Collectors.toSet());
            var indexes = indexes(collection, visible, deadline);
            List<String> primaryKey = indexes.stream().anyMatch(MongoDatabaseAdapter::isIdIndex) ? List.of("_id") : List.of();
            var details = new Schema.EntityMetadata(primaryKey, indexes, Map.of(), sample.occurrences());
            return new Schema.Entity(name, "COLLECTION", sample.fields(), List.of(), details);
        }

        private Sample sample(MongoCollection<Document> collection, long deadline) {
            Map<String, Discovery> fields = new TreeMap<>();
            int samples = 0;
            long budget = deadline - System.nanoTime();
            if (budget <= 0) {
                throw new DatabaseFailure("QUERY_TIMEOUT", "MongoDB schema discovery reached its time limit.");
            }
            try (var docs = collection.find().limit(settings.schemaSampleSize())
                    .batchSize(Math.min(20, settings.schemaSampleSize())).maxTime(budget, TimeUnit.NANOSECONDS).iterator()) {
                while (docs.hasNext()) {
                    inspect(docs.next(), "", 0, fields);
                    samples++;
                    if (System.nanoTime() > deadline) {
                        throw new DatabaseFailure("QUERY_TIMEOUT", "MongoDB schema discovery reached its time limit.");
                    }
                }
            }
            int size = samples;
            Map<String, Double> occurrences = new LinkedHashMap<>();
            fields.forEach((name, discovery) -> occurrences.put(name, (double) discovery.occurrences / size));
            return new Sample(fields.entrySet().stream().map(entry -> entry.getValue().field(entry.getKey(), size)).toList(),
                    Map.copyOf(occurrences));
        }

        private List<Schema.Index> indexes(MongoCollection<Document> collection, Set<String> visible, long deadline) {
            long budget = deadline - System.nanoTime();
            if (budget <= 0) {
                return List.of();
            }
            var indexes = new ArrayList<Schema.Index>();
            try (var rows = collection.listIndexes().maxTime(budget, TimeUnit.NANOSECONDS).iterator()) {
                while (indexes.size() < 32 && rows.hasNext()) {
                    var row = rows.next();
                    if (!(row.get("name") instanceof String name) || !(row.get("key") instanceof Document keys) ||
                            keys.isEmpty() || !visible.containsAll(keys.keySet()) || row.containsKey("partialFilterExpression")) {
                        continue;
                    }
                    List<String> fields = List.copyOf(keys.keySet());
                    boolean unique = Boolean.TRUE.equals(row.getBoolean("unique")) || isIdIndex(name, fields);
                    indexes.add(new Schema.Index(name, fields, unique));
                }
            } catch (MongoCommandException error) {
                // Scoped roles may not list indexes, and MongoDB views have no index catalog.
                if (error.getErrorCode() != 13 && error.getErrorCode() != 26 && error.getErrorCode() != 166) {
                    throw error;
                }
            }
            return List.copyOf(indexes);
        }

        private void inspect(Document source, String prefix, int depth, Map<String, Discovery> fields) {
            if (depth > 7) {
                return;
            }
            for (var pair : source.entrySet()) {
                String localName = pair.getKey();
                String field = prefix + localName;
                if (!SchemaPolicy.safeMongoPath(localName) || localName.contains(".") || localName.startsWith("_datatalk_")) {
                    continue;
                }
                Object value = pair.getValue();
                if (SchemaPolicy.allowsField(config, field) && (fields.size() < 160 || fields.containsKey(field))) {
                    fields.computeIfAbsent(field, unused -> new Discovery()).add(value);
                }
                if (value instanceof Document nested) {
                    inspect(nested, field + ".", depth + 1, fields);
                }
            }
        }

        @Override
        public QueryResult execute(ValidatedQuery plan) {
            long start = System.nanoTime();
            BoundedRows rows = new BoundedRows(mapper, plan.limit(), settings.maxResponseBytes() / 3);
            try (var cursor = database.getCollection(plan.source().name()).aggregate(compiler.compile(plan, false))
                    .allowDiskUse(false).batchSize(Math.min(100, plan.limit() + 1)).maxTime(timeout, TimeUnit.SECONDS)
                    .iterator()) {
                boolean found = false;
                while (cursor.hasNext()) {
                    found = true;
                    Document result = cursor.next();
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int index = 0; index < plan.columns().size(); index++) {
                        row.put(plan.columns().get(index), BoundedRows.normalize(result.get(MongoCompiler.outputKey(index))));
                    }
                    if (!rows.append(row)) {
                        break;
                    }
                }
                if (!found && plan.offset() == 0) {
                    addEmptyAggregate(plan, rows);
                }
            } catch (MongoException error) {
                throw failure(error);
            }
            return new QueryResult(plan.columns(), rows.rows(), explain(plan),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), rows.truncated());
        }

        @Override
        public String explain(ValidatedQuery plan) {
            return compiler.compile(plan, true).stream().map(Document::toJson).collect(Collectors.joining(",\n", "[\n", "\n]"));
        }

        @Override
        public void close() {
            client.close();
        }
    }

    private static void addEmptyAggregate(ValidatedQuery plan, BoundedRows results) {
        var query = plan.query();
        if (query.operation() == Uql.Operation.COUNT) {
            results.append(Map.of("count", 0L));
        } else if (plan.aggregated() && query.dimensions().isEmpty() && query.dateGroups().isEmpty()) {
            Map<String, Object> row = new LinkedHashMap<>();
            query.metrics().forEach(metric -> row.put(metric.alias(), metric.function() == Uql.Function.COUNT ? 0L : null));
            results.append(row);
        }
    }

    private static final class Discovery {
        private String type;
        private int nonNull;
        private int occurrences;

        void add(Object value) {
            occurrences++;
            if (value == null) {
                return;
            }
            nonNull++;
            String next = switch (value) {
                case String ignored -> "STRING";
                case Boolean ignored -> "BOOLEAN";
                case Integer ignored -> "INTEGER";
                case Long ignored -> "INTEGER";
                case Decimal128 ignored -> "DECIMAL";
                case Number ignored -> "DECIMAL";
                case Date ignored -> "DATETIME";
                case ObjectId ignored -> "OBJECT_ID";
                case Document ignored -> "OBJECT";
                case List<?> ignored -> "ARRAY";
                default -> "UNSUPPORTED";
            };
            if (type == null || type.equals(next)) {
                type = next;
            } else if (Set.of("INTEGER", "DECIMAL", "NUMBER").contains(type) &&
                    Set.of("INTEGER", "DECIMAL").contains(next)) {
                type = "NUMBER";
            } else {
                type = "MIXED";
            }
        }

        Schema.Field field(String name, int samples) {
            return new Schema.Field(name, type == null ? "NULL" : type, nonNull < samples);
        }
    }

    private record Sample(List<Schema.Field> fields, Map<String, Double> occurrences) {}

    private static boolean isIdIndex(Schema.Index index) {
        return isIdIndex(index.name(), index.fields());
    }

    private static boolean isIdIndex(String name, List<String> fields) {
        return name.equals("_id_") && fields.equals(List.of("_id"));
    }

    private static DatabaseFailure failure(MongoException error) {
        if (error instanceof MongoSecurityException) {
            return new DatabaseFailure("DATABASE_AUTH_FAILED", "MongoDB rejected the database credentials.");
        }
        if (error instanceof MongoExecutionTimeoutException || error instanceof MongoTimeoutException) {
            return new DatabaseFailure("QUERY_TIMEOUT", "The MongoDB operation reached its time limit.");
        }
        if (error.getCode() == 13 || error.getCode() == 18) {
            return new DatabaseFailure("DATABASE_AUTH_FAILED", "MongoDB denied database access.");
        }
        return new DatabaseFailure("MONGODB_OPERATION_FAILED", "MongoDB could not complete the requested operation.");
    }
}
