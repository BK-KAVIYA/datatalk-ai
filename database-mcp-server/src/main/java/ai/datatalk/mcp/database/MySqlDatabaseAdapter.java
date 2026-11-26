package ai.datatalk.mcp.database;

import ai.datatalk.mcp.McpSettings;
import ai.datatalk.shared.ConnectionConfig;
import ai.datatalk.shared.QueryResult;
import ai.datatalk.shared.Schema;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

@Component
class MySqlDatabaseAdapter implements DatabaseAdapter {
    private static final Set<String> SSL_MODES = Set.of("DISABLED", "PREFERRED", "REQUIRED", "VERIFY_CA", "VERIFY_IDENTITY");
    private final McpSettings settings;
    private final ObjectMapper mapper;
    private final SqlCompiler compiler = new SqlCompiler();

    MySqlDatabaseAdapter(McpSettings settings, ObjectMapper mapper) {
        this.settings = settings;
        this.mapper = mapper;
    }

    @Override
    public ConnectionConfig.DatabaseType type() {
        return ConnectionConfig.DatabaseType.MYSQL;
    }

    @Override
    public Session open(ConnectionConfig config, String secret) {
        String ssl = config.tlsMode() == null || config.tlsMode().isBlank()
                ? "VERIFY_IDENTITY" : config.tlsMode().toUpperCase(Locale.ROOT);
        if (!SSL_MODES.contains(ssl)) {
            throw new DatabaseFailure("INVALID_CONNECTION", "Select a supported MySQL SSL mode.");
        }
        int connectSeconds = Math.clamp(config.connectTimeoutSeconds(), 1, 30);
        HikariConfig pool = new HikariConfig();
        pool.setPoolName("datatalk-mysql");
        pool.setDriverClassName("com.mysql.cj.jdbc.Driver");
        pool.setJdbcUrl("jdbc:mysql://" + config.host() + ":" + config.port() + "/" + config.database());
        pool.setUsername(config.username());
        pool.setPassword(secret);
        pool.setReadOnly(true);
        pool.setMinimumIdle(0);
        pool.setMaximumPoolSize(Math.clamp(config.maxPoolSize(), 1, 12));
        pool.setConnectionTimeout(connectSeconds * 1000L);
        pool.setIdleTimeout(60_000);
        pool.setInitializationFailTimeout(-1);
        pool.addDataSourceProperty("sslMode", ssl);
        pool.addDataSourceProperty("connectTimeout", connectSeconds * 1000);
        pool.addDataSourceProperty("socketTimeout", settings.timeout(config.queryTimeoutSeconds()) * 1000);
        pool.addDataSourceProperty("connectionTimeZone", "UTC");
        pool.addDataSourceProperty("forceConnectionTimeZoneToSession", "true");
        pool.addDataSourceProperty("allowMultiQueries", "false");
        pool.addDataSourceProperty("allowLoadLocalInfile", "false");
        pool.addDataSourceProperty("useCursorFetch", "true");
        pool.addDataSourceProperty("useServerPrepStmts", "true");
        pool.addDataSourceProperty("allowPublicKeyRetrieval", "false");
        return new MySqlSession(config, new HikariDataSource(pool));
    }

    @Override
    public Map<String, Object> capabilities() {
        return Map.of("databaseType", type(), "readOnly", true, "relationalJoins", true,
                "lookups", false, "dateGrouping", true, "nestedFields", false,
                "maxRows", settings.maxRows());
    }

    private final class MySqlSession implements Session {
        private final ConnectionConfig config;
        private final HikariDataSource source;

        MySqlSession(ConnectionConfig config, HikariDataSource source) {
            this.config = config;
            this.source = source;
        }

        @Override
        public void test() {
            try (Connection connection = source.getConnection()) {
                if (!connection.isValid(settings.timeout(config.queryTimeoutSeconds()))) {
                    throw new DatabaseFailure("DATABASE_UNAVAILABLE", "MySQL validation did not succeed.");
                }
            } catch (SQLException error) {
                throw failure(error);
            }
        }

        @Override
        public Schema discover() {
            try (Connection connection = source.getConnection()) {
                DatabaseMetaData metadata = connection.getMetaData();
                List<Schema.Entity> entities = new ArrayList<>();
                try (ResultSet tables = metadata.getTables(config.database(), null, "%", new String[]{"TABLE", "VIEW"})) {
                    while (entities.size() < 128 && tables.next()) {
                        String name = tables.getString("TABLE_NAME");
                        if (name.length() <= 64 && SchemaPolicy.allowsEntity(config, name)) {
                            entities.add(entity(metadata, name, tables.getString("TABLE_TYPE")));
                        }
                    }
                }
                return new Schema(config.id(), List.copyOf(entities));
            } catch (SQLException error) {
                throw failure(error);
            }
        }

        private Schema.Entity entity(DatabaseMetaData metadata, String name, String type) throws SQLException {
            Map<String, String> descriptions = new LinkedHashMap<>();
            List<Schema.Field> fields = fields(metadata, name, descriptions);
            Set<String> visible = fields.stream().map(Schema.Field::name).collect(Collectors.toSet());
            boolean table = "TABLE".equals(type);
            var details = new Schema.EntityMetadata(table ? primaryKey(metadata, name, visible) : List.of(),
                    table ? indexes(metadata, name, visible) : List.of(), Map.copyOf(descriptions), Map.of());
            return new Schema.Entity(name, type, fields, relationships(metadata, name), details);
        }

        private List<Schema.Field> fields(DatabaseMetaData metadata, String table, Map<String, String> descriptions)
                throws SQLException {
            List<Schema.Field> fields = new ArrayList<>();
            String escape = metadata.getSearchStringEscape();
            String tablePattern = table.replace(escape, escape + escape)
                    .replace("_", escape + "_").replace("%", escape + "%");
            try (ResultSet columns = metadata.getColumns(config.database(), null, tablePattern, "%")) {
                while (fields.size() < 160 && columns.next()) {
                    String name = columns.getString("COLUMN_NAME");
                    if (table.equals(columns.getString("TABLE_NAME")) && SchemaPolicy.allowsField(config, name)) {
                        fields.add(new Schema.Field(name,
                                dataType(columns.getInt("DATA_TYPE"), columns.getString("TYPE_NAME")),
                                columns.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls));
                        String description = columns.getString("REMARKS");
                        if (description != null && !description.isBlank()) {
                            String text = description.replaceAll("\\p{Cntrl}", " ").strip();
                            if (!text.isEmpty()) {
                                int end = text.offsetByCodePoints(0, Math.min(256, text.codePointCount(0, text.length())));
                                descriptions.put(name, text.substring(0, end));
                            }
                        }
                    }
                }
            }
            return List.copyOf(fields);
        }

        private List<String> primaryKey(DatabaseMetaData metadata, String table, Set<String> visible) throws SQLException {
            var columns = new TreeMap<Short, String>();
            try (ResultSet keys = metadata.getPrimaryKeys(config.database(), null, table)) {
                while (keys.next()) {
                    columns.put(keys.getShort("KEY_SEQ"), keys.getString("COLUMN_NAME"));
                }
            }
            return visible.containsAll(columns.values()) ? List.copyOf(columns.values()) : List.of();
        }

        private List<Schema.Index> indexes(DatabaseMetaData metadata, String table, Set<String> visible) throws SQLException {
            var indexes = new LinkedHashMap<String, IndexColumns>();
            try (ResultSet rows = metadata.getIndexInfo(config.database(), null, table, false, true)) {
                while (rows.next()) {
                    String name = rows.getString("INDEX_NAME");
                    if (name == null || rows.getShort("TYPE") == DatabaseMetaData.tableIndexStatistic) {
                        continue;
                    }
                    var index = indexes.get(name);
                    if (index == null) {
                        index = new IndexColumns(!rows.getBoolean("NON_UNIQUE"), new TreeMap<>());
                        indexes.put(name, index);
                    }
                    index.fields().put(rows.getShort("ORDINAL_POSITION"), rows.getString("COLUMN_NAME"));
                }
            }
            return indexes.entrySet().stream()
                    .filter(entry -> visible.containsAll(entry.getValue().fields().values()))
                    .limit(32)
                    .map(entry -> new Schema.Index(entry.getKey(), List.copyOf(entry.getValue().fields().values()),
                            entry.getValue().unique()))
                    .toList();
        }

        private List<Schema.Relationship> relationships(DatabaseMetaData metadata, String table) throws SQLException {
            List<Schema.Relationship> relationships = new ArrayList<>();
            Map<String, List<Schema.Relationship>> foreignKeys = new LinkedHashMap<>();
            try (ResultSet keys = metadata.getImportedKeys(config.database(), null, table)) {
                int index = 0;
                while (index++ < 128 && keys.next()) {
                    if (config.database().equals(keys.getString("PKTABLE_CAT"))) {
                        var record = new Schema.Relationship(keys.getString("FKCOLUMN_NAME"),
                                keys.getString("PKTABLE_NAME"), keys.getString("PKCOLUMN_NAME"));
                        foreignKeys.computeIfAbsent(keys.getString("FK_NAME"), ignored -> new ArrayList<>()).add(record);
                    }
                }
                foreignKeys.values().stream().filter(key -> key.size() == 1).map(List::getFirst)
                        .forEach(relationships::add);
            }
            return SchemaPolicy.visibleRelationships(config, relationships);
        }

        @Override
        public QueryResult execute(ValidatedQuery plan) {
            long start = System.nanoTime();
            SqlCompiler.Statement statement = compiler.compile(plan);
            BoundedRows rows = new BoundedRows(mapper, plan.limit(), settings.maxResponseBytes() / 3);
            try (Connection connection = source.getConnection();
                 PreparedStatement prepared = connection.prepareStatement(statement.sql())) {
                prepared.setQueryTimeout(settings.timeout(config.queryTimeoutSeconds()));
                prepared.setFetchSize(Math.min(128, plan.limit() + 1));
                for (int index = 0; index < statement.parameters().size(); index++) {
                    Object parameter = statement.parameters().get(index);
                    if (parameter instanceof java.sql.Timestamp timestamp) {
                        prepared.setTimestamp(index + 1, timestamp, Calendar.getInstance(TimeZone.getTimeZone("UTC")));
                    } else {
                        prepared.setObject(index + 1, parameter);
                    }
                }
                try (ResultSet results = prepared.executeQuery()) {
                    while (results.next()) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int index = 0; index < plan.columns().size(); index++) {
                            row.put(plan.columns().get(index), BoundedRows.normalize(results.getObject(index + 1)));
                        }
                        if (!rows.append(row)) {
                            break;
                        }
                    }
                }
            } catch (SQLException error) {
                throw failure(error);
            }
            return new QueryResult(plan.columns(), rows.rows(), statement.sql(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), rows.truncated());
        }

        @Override
        public String explain(ValidatedQuery plan) {
            return compiler.compile(plan).sql();
        }

        @Override
        public void close() {
            source.close();
        }
    }

    private record IndexColumns(boolean unique, TreeMap<Short, String> fields) {}

    private static String dataType(int type, String typeName) {
        String nativeType = typeName.toUpperCase(Locale.ROOT);
        if (nativeType.startsWith("BIGINT") && nativeType.contains("UNSIGNED")) {
            return "DECIMAL";
        }
        return switch (type) {
            case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT -> "INTEGER";
            case Types.FLOAT, Types.REAL, Types.DOUBLE, Types.DECIMAL, Types.NUMERIC -> "DECIMAL";
            case Types.DATE -> "DATE";
            case Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE -> "DATETIME";
            case Types.CHAR, Types.VARCHAR, Types.LONGVARCHAR, Types.NCHAR, Types.NVARCHAR, Types.LONGNVARCHAR -> "STRING";
            case Types.BIT, Types.BOOLEAN -> "BOOLEAN";
            default -> "UNSUPPORTED";
        };
    }

    private static DatabaseFailure failure(SQLException error) {
        String state = error.getSQLState();
        if (state != null && state.startsWith("28")) {
            return new DatabaseFailure("DATABASE_AUTH_FAILED", "MySQL rejected the database credentials.");
        }
        if (error instanceof java.sql.SQLTimeoutException || error.getErrorCode() == 3024) {
            return new DatabaseFailure("QUERY_TIMEOUT", "The MySQL operation reached its time limit.");
        }
        return new DatabaseFailure("MYSQL_OPERATION_FAILED", "MySQL could not complete the requested operation.");
    }
}
