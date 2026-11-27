package ai.datatalk.app;

import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

import ai.datatalk.mcp.DatabaseMcpClient;
import com.fasterxml.jackson.annotation.JsonProperty;
import ai.datatalk.shared.ConnectionConfig;
import ai.datatalk.shared.ConnectionConfig.DatabaseType;
import ai.datatalk.shared.CredentialCipher;
import ai.datatalk.shared.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

@Service
public class ConnectionService {
    static final String COLLECTION = "connections";
    private static final Logger log = LoggerFactory.getLogger(ConnectionService.class);
    private static final Set<String> MYSQL_TLS = Set.of("DISABLED", "PREFERRED", "REQUIRED", "VERIFY_CA", "VERIFY_IDENTITY");
    private static final Set<String> MONGO_TLS = Set.of("DISABLED", "REQUIRED", "VERIFY_IDENTITY");
    private final MongoTemplate mongo;
    private final DatabaseMcpClient mcp;
    private final CredentialCipher cipher;
    private final String localDatabaseHost;

    ConnectionService(MongoTemplate mongo, DatabaseMcpClient mcp, @Value("${CREDENTIAL_ENCRYPTION_KEY:}") String key,
                      @Value("${LOCAL_DATABASE_HOST:}") String localDatabaseHost) {
        this.mongo = mongo;
        this.mcp = mcp;
        this.cipher = new CredentialCipher(key);
        this.localDatabaseHost = clean(localDatabaseHost);
    }

    public ConnectionView requireActive(AuthenticatedUser actor, String id) {
        ConnectionView current = view(find(actor, id));
        if (!current.enabled()) {
            throw ApiException.badRequest("CONNECTION_DISABLED", "This database connection is disabled.");
        }
        return current;
    }

    List<ConnectionView> list(AuthenticatedUser actor, int page, int size) {
        return mongo.find(query(where("workspaceId").is(actor.workspaceId())).with(Sort.by("name", "_id"))
            .skip((long) page * size).limit(size), Document.class, COLLECTION).stream().map(this::view).toList();
    }

    ConnectionView get(AuthenticatedUser actor, String id) {
        return view(find(actor, id));
    }

    ConnectionView create(AuthenticatedUser actor, ConnectionInput input) {
        actor.requireAdmin();
        ConnectionConfig config = toConfig(actor, UUID.randomUUID().toString(), input, null);
        var document = persistable(config, new Date());
        mongo.insert(document, COLLECTION);
        return view(document);
    }

    /** Demo connections are created from server-side settings, so users never see or submit their credentials. */
    ConnectionView createDemo(AuthenticatedUser actor, ConnectionInput input) {
        actor.requireAdmin();
        ConnectionConfig config = toConfig(actor, UUID.randomUUID().toString(), input, null);
        var document = persistable(config, new Date()).append("demo", true);
        mongo.insert(document, COLLECTION);
        return view(document);
    }

    List<ConnectionView> demoConnections(AuthenticatedUser actor) {
        return mongo.find(query(where("workspaceId").is(actor.workspaceId()).and("demo").is(true)).with(Sort.by("name")),
            Document.class, COLLECTION).stream().map(this::view).toList();
    }

    ConnectionView update(AuthenticatedUser actor, String id, ConnectionInput input) {
        actor.requireAdmin();
        Document prior = find(actor, id);
        if (prior.getBoolean("demo", false)) {
            throw ApiException.badRequest("DEMO_CONNECTION_READ_ONLY", "Demo connections cannot be edited. Remove it and add your own database instead.");
        }
        ConnectionConfig config = toConfig(actor, id, input, read(prior));
        Document replacement = persistable(config, prior.getDate("createdAt"));
        var result = mongo.getCollection(COLLECTION).replaceOne(
            new Document("_id", id).append("workspaceId", actor.workspaceId()).append("revision", prior.getString("revision")),
            replacement
        );
        if (result.getMatchedCount() != 1) {
            throw ApiException.conflict("This connection changed. Reload it and try again.");
        }
        invalidate(actor.workspaceId(), id);
        return view(replacement);
    }

    void delete(AuthenticatedUser actor, String id) {
        actor.requireAdmin();
        if (mongo.remove(query(where("_id").is(id).and("workspaceId").is(actor.workspaceId())), COLLECTION).getDeletedCount() == 0) {
            throw ApiException.notFound("This database connection does not exist.");
        }
        invalidate(actor.workspaceId(), id);
    }

    Map<String, Object> test(AuthenticatedUser actor, ConnectionInput input) {
        actor.requireAdmin();
        if (input.id() != null && !input.id().isBlank()) {
            ConnectionConfig prior = read(find(actor, input.id()));
            return mcp.test(actor.workspaceId(), toConfig(actor, input.id(), input, prior));
        }
        return mcp.test(actor.workspaceId(), toConfig(actor, UUID.randomUUID().toString(), input, null));
    }

    Map<String, Object> testSaved(AuthenticatedUser actor, String id) {
        actor.requireAdmin();
        return mcp.test(actor.workspaceId(), read(find(actor, id)));
    }

    Schema schema(AuthenticatedUser actor, String id, boolean refresh) {
        Document prior = find(actor, id);
        if (refresh) {
            actor.requireAdmin();
        }
        if (!view(prior).enabled()) {
            throw ApiException.badRequest("CONNECTION_DISABLED", "This database connection is disabled.");
        }
        Schema schema = mcp.discover(actor.workspaceId(), id, refresh);
        mongo.updateFirst(query(where("_id").is(id).and("workspaceId").is(actor.workspaceId())
            .and("revision").is(prior.getString("revision"))), new Update()
            .set("lastSchemaRefresh", Instant.now()).set("entityCount", schema.entities().size()), COLLECTION);
        return schema;
    }

    Map<String, Object> capabilities(AuthenticatedUser actor, String id) {
        requireActive(actor, id);
        return mcp.capabilities(actor.workspaceId(), id);
    }

    private void invalidate(String workspaceId, String id) {
        try {
            mcp.invalidate(workspaceId, id);
        } catch (RuntimeException unavailable) {
            log.warn("Could not notify MCP about connection change connectionId={} type={}", id,
                unavailable.getClass().getSimpleName());
        }
    }

    private Document find(AuthenticatedUser actor, String id) {
        if (id == null || id.isBlank()) {
            throw ApiException.badRequest("CONNECTION_REQUIRED", "Select a database connection.");
        }
        var document = mongo.findOne(query(where("_id").is(id).and("workspaceId").is(actor.workspaceId())),
            Document.class, COLLECTION);
        if (document == null) {
            throw ApiException.notFound("This database connection does not exist.");
        }
        return document;
    }

    private ConnectionConfig read(Document document) {
        return mongo.getConverter().read(ConnectionConfig.class, document);
    }

    private Document persistable(ConnectionConfig config, Date created) {
        Document document = new Document();
        mongo.getConverter().write(config, document);
        return document.append("createdAt", created).append("updatedAt", new Date()).append("revision", UUID.randomUUID().toString());
    }

    private ConnectionView view(Document document) {
        ConnectionConfig config = read(document);
        return new ConnectionView(config.id(), config.name(), config.type(), config.host(), config.port(), config.database(),
            config.username(), config.authDatabase(), config.tlsMode(), config.replicaSet(), config.connectTimeoutSeconds(),
            config.queryTimeoutSeconds(), config.maxPoolSize(), config.enabled(), config.allowedEntities(), config.excludedFields(),
            config.encryptedSecret() != null && !config.encryptedSecret().isBlank(),
            config.type() == DatabaseType.MONGODB && config.host() == null,
            document.getDate("createdAt").toInstant(), document.getDate("updatedAt").toInstant(),
            document.getDate("lastSchemaRefresh") == null ? null : document.getDate("lastSchemaRefresh").toInstant(),
            document.getInteger("entityCount", 0), document.getBoolean("demo", false)
        );
    }

    /** Expands a connection string into individual fields so the rest of the flow handles a single shape. */
    static ConnectionInput resolve(ConnectionInput input) {
        String connectionString = clean(input.connectionString());
        if (connectionString != null) {
            if (clean(input.host()) != null || clean(input.uri()) != null) {
                throw ApiException.badRequest("INVALID_CONNECTION_STRING",
                    "Use either a connection string or individual connection fields, not both.");
            }
            var parsed = ConnectionStrings.parse(connectionString);
            if (input.type() != null && input.type() != parsed.type()) {
                throw ApiException.badRequest("INVALID_CONNECTION_STRING", "This is a " + label(parsed.type())
                    + " connection string, but " + label(input.type()) + " is selected.");
            }
            String database = clean(input.database());
            if (database != null && parsed.database() != null && !database.equals(parsed.database())) {
                throw ApiException.badRequest("INVALID_CONNECTION_STRING",
                    "The database name differs from the one in the connection string. Clear one of them.");
            }
            // A separately entered password wins, so the string can be shared without one.
            String password = input.password() != null && !input.password().isEmpty() ? input.password() : parsed.password();
            String tlsMode = clean(input.tlsMode()) != null ? input.tlsMode() : parsed.tlsMode();
            String authDatabase = clean(input.authDatabase()) != null ? input.authDatabase() : parsed.authDatabase();
            String replicaSet = clean(input.replicaSet()) != null ? input.replicaSet() : parsed.replicaSet();
            String username = parsed.username() != null ? parsed.username() : input.username();
            input = new ConnectionInput(input.id(), input.name(), parsed.type(), null, parsed.host(),
                parsed.port() != null ? parsed.port() : input.port(), database != null ? database : parsed.database(),
                username, password, null, authDatabase, tlsMode, replicaSet, input.connectTimeoutSeconds(),
                input.queryTimeoutSeconds(), input.maxPoolSize(), input.enabled(), input.allowedEntities(),
                input.excludedFields());
        }
        if (input.type() == null) {
            throw ApiException.badRequest("CONNECTION_TYPE_REQUIRED", "Select MySQL or MongoDB.");
        }
        String database = clean(input.database());
        if (database == null || database.length() > 128) {
            throw ApiException.badRequest("DATABASE_REQUIRED",
                "Enter the database name, or include it in the connection string (for example …:3306/sales).");
        }
        if (input.username() != null && input.username().length() > 128) {
            throw ApiException.badRequest("INVALID_CONNECTION_STRING", "The username must be 128 characters or fewer.");
        }
        return input;
    }

    /**
     * DataTalk runs in containers, where "localhost" is the container itself. When the operator names the address of
     * the machine running DataTalk (for Docker, host.docker.internal), a loopback host is rewritten to it, so connection
     * strings copied from local tools work. The rewritten host still has to be in DATABASE_ALLOWED_HOSTS. A MongoDB
     * replica-set name is dropped because the members advertise loopback addresses that are unreachable from here;
     * DataTalk then talks to that one server directly.
     */
    static ConnectionInput forLocalHost(ConnectionInput input, String localHost) {
        String host = clean(input.host());
        if (localHost == null || host == null || !isLoopback(host)) {
            return input;
        }
        String replicaSet = input.type() == DatabaseType.MONGODB ? null : input.replicaSet();
        return new ConnectionInput(input.id(), input.name(), input.type(), input.connectionString(), localHost,
            input.port(), input.database(), input.username(), input.password(), input.uri(), input.authDatabase(),
            input.tlsMode(), replicaSet, input.connectTimeoutSeconds(), input.queryTimeoutSeconds(), input.maxPoolSize(),
            input.enabled(), input.allowedEntities(), input.excludedFields());
    }

    private static boolean isLoopback(String host) {
        String value = host.toLowerCase(java.util.Locale.ROOT);
        if (value.startsWith("[") && value.endsWith("]")) {
            value = value.substring(1, value.length() - 1);
        }
        return value.equals("localhost") || value.endsWith(".localhost") || value.equals("::1") || value.equals("0.0.0.0")
            || value.matches("127\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}");
    }

    private static String label(DatabaseType type) {
        return type == DatabaseType.MYSQL ? "MySQL" : "MongoDB";
    }

    private ConnectionConfig toConfig(AuthenticatedUser actor, String id, ConnectionInput rawInput, ConnectionConfig prior) {
        ConnectionInput input = forLocalHost(resolve(rawInput), localDatabaseHost);
        String host = clean(input.host());
        String uri = clean(input.uri());
        String password = input.password();
        boolean useUri = input.type() == DatabaseType.MONGODB && (uri != null || host == null);
        if (useUri) {
            if (uri != null && !uri.startsWith("mongodb://") && !uri.startsWith("mongodb+srv://")) {
                throw ApiException.badRequest("INVALID_CONNECTION_URI", "Enter a MongoDB connection URI.");
            }
            if (uri != null && host != null) {
                throw ApiException.badRequest("INVALID_CONNECTION_URI", "Choose either a MongoDB URI or individual connection fields.");
            }
            if (uri == null && (prior == null || prior.host() != null || prior.type() != DatabaseType.MONGODB)) {
                throw ApiException.badRequest("CONNECTION_HOST_REQUIRED", "Enter a connection host or MongoDB URI.");
            }
            password = uri;
        } else if (host == null || !host.matches("[A-Za-z0-9.:_-]+") || uri != null) {
            throw ApiException.badRequest("INVALID_CONNECTION_HOST", "Enter a valid database hostname.");
        }
        if (password != null && password.isEmpty()) {
            password = null;
        }
        String username = useUri ? null : clean(input.username());
        String encryptedSecret;
        if (password != null) {
            encryptedSecret = cipher.encrypt(actor.workspaceId(), id, password);
        } else if (prior != null && prior.type() == input.type() && Objects.equals(prior.host(), host)
            && Objects.equals(prior.username(), username)) {
            encryptedSecret = prior.encryptedSecret();
        } else {
            encryptedSecret = null;
        }

        String tlsMode = clean(input.tlsMode());
        if (tlsMode != null) {
            tlsMode = tlsMode.toUpperCase(Locale.ROOT);
            Set<String> supported = input.type() == DatabaseType.MYSQL ? MYSQL_TLS : MONGO_TLS;
            if (!supported.contains(tlsMode)) {
                throw ApiException.badRequest("INVALID_TLS_MODE", "Select a TLS mode supported by this database type.");
            }
        }
        return new ConnectionConfig(id, actor.workspaceId(), input.name().strip(), input.type(), host,
            defaultValue(input.port(), input.type() == DatabaseType.MYSQL ? 3306 : 27017), input.database().strip(),
            username, encryptedSecret, clean(input.authDatabase()), tlsMode, clean(input.replicaSet()),
            defaultValue(input.connectTimeoutSeconds(), 5), defaultValue(input.queryTimeoutSeconds(), 30),
            defaultValue(input.maxPoolSize(), 4), input.enabled() == null || input.enabled(),
            normalizeNames(input.allowedEntities()), normalizeNames(input.excludedFields()));
    }

    private static List<String> normalizeNames(List<String> values) {
        return values == null ? List.of() : values.stream().map(String::strip).distinct().toList();
    }

    private static String clean(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static int defaultValue(Integer value, int alternative) {
        return value == null ? alternative : value;
    }

    public record ConnectionView(String id, String name, DatabaseType type, String host, int port, String database,
                                 String username, String authDatabase, String tlsMode, String replicaSet,
                                 int connectTimeoutSeconds, int queryTimeoutSeconds, int maxPoolSize,
                                 boolean enabled, List<String> allowedEntities, List<String> excludedFields,
                                 boolean configured, boolean uriConfigured, Instant createdAt, Instant updatedAt,
                                 Instant lastSchemaRefresh, int entityCount, boolean demo) {
        @JsonProperty("status")
        public String status() {
            return !enabled ? "DISABLED" : lastSchemaRefresh == null ? "UNVERIFIED" : "CONNECTED";
        }
    }

    /**
     * Either {@code connectionString} (plus an optional separate {@code password}), individual host fields,
     * or a legacy MongoDB {@code uri}. With a connection string, {@code type} and {@code database} may be omitted.
     */
    record ConnectionInput(@Size(max = 100) String id,
                           @NotBlank @Size(max = 120) String name, DatabaseType type,
                           @Size(max = 4096) String connectionString,
                           @Size(max = 253) String host, @Min(1) @Max(65535) Integer port,
                           @Size(max = 128) String database, @Size(max = 128) String username,
                           @Size(max = 4096) String password, @Size(max = 4096) String uri,
                           @Size(max = 128) String authDatabase, @Size(max = 24) String tlsMode,
                           @Size(max = 128) String replicaSet, @Min(1) @Max(30) Integer connectTimeoutSeconds,
                           @Min(1) @Max(120) Integer queryTimeoutSeconds, @Min(1) @Max(20) Integer maxPoolSize,
                           Boolean enabled, @Size(max = 500) List<@NotBlank @Size(max = 256) String> allowedEntities,
                           @Size(max = 500) List<@NotBlank @Size(max = 256) String> excludedFields) {}
}
