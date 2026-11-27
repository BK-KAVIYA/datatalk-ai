package ai.datatalk.app;

import ai.datatalk.app.ConnectionService.ConnectionInput;
import ai.datatalk.shared.ConnectionConfig.DatabaseType;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConnectionStringsTest {
    @Test
    void parsesMysqlStringsIncludingJdbcForm() {
        var parsed = ConnectionStrings.parse("mysql://reader@db.internal:3307/sales?ssl-mode=verify_identity");
        assertThat(parsed.type()).isEqualTo(DatabaseType.MYSQL);
        assertThat(parsed.host()).isEqualTo("db.internal");
        assertThat(parsed.port()).isEqualTo(3307);
        assertThat(parsed.database()).isEqualTo("sales");
        assertThat(parsed.username()).isEqualTo("reader");
        assertThat(parsed.password()).isNull();
        assertThat(parsed.tlsMode()).isEqualTo("VERIFY_IDENTITY");

        var jdbc = ConnectionStrings.parse("jdbc:mysql://db.internal/sales?useSSL=false");
        assertThat(jdbc.port()).isNull();
        assertThat(jdbc.tlsMode()).isEqualTo("DISABLED");
    }

    @Test
    void decodesEmbeddedPasswordsWithoutTurningPlusIntoSpace() {
        var parsed = ConnectionStrings.parse("mysql://reader:p%40ss+w%2Frd@db:3306/sales");
        assertThat(parsed.password()).isEqualTo("p@ss+w/rd");
    }

    @Test
    void parsesMongoOptions() {
        var parsed = ConnectionStrings.parse(
            "mongodb://reader@mongo.internal:27018/sales?authSource=admin&replicaSet=rs0&tls=true");
        assertThat(parsed.type()).isEqualTo(DatabaseType.MONGODB);
        assertThat(parsed.port()).isEqualTo(27018);
        assertThat(parsed.authDatabase()).isEqualTo("admin");
        assertThat(parsed.replicaSet()).isEqualTo("rs0");
        assertThat(parsed.tlsMode()).isEqualTo("VERIFY_IDENTITY");
        assertThat(ConnectionStrings.parse("mongodb://mongo/sales").tlsMode()).isEqualTo("DISABLED");
    }

    @Test
    void rejectsUnsupportedStrings() {
        assertThatThrownBy(() -> ConnectionStrings.parse("postgres://db/sales")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> ConnectionStrings.parse("mongodb+srv://cluster.example.net/sales"))
            .hasMessageContaining("mongodb+srv");
        assertThatThrownBy(() -> ConnectionStrings.parse("mongodb://a:27017,b:27017/sales"))
            .hasMessageContaining("several hosts");
        assertThatThrownBy(() -> ConnectionStrings.parse("mysql://db:99999/sales")).hasMessageContaining("port");
        assertThatThrownBy(() -> ConnectionStrings.parse("mongodb://db/sales?tls=true&tlsAllowInvalidHostnames=true"))
            .hasMessageContaining("hostname");
    }

    @Test
    void resolvesStringIntoFieldsAndPrefersTheSeparatePassword() {
        var resolved = ConnectionService.resolve(input(null, "mysql://reader:inline@db:3306/sales", null, "typed"));
        assertThat(resolved.type()).isEqualTo(DatabaseType.MYSQL);
        assertThat(resolved.host()).isEqualTo("db");
        assertThat(resolved.database()).isEqualTo("sales");
        assertThat(resolved.username()).isEqualTo("reader");
        assertThat(resolved.password()).isEqualTo("typed");
        assertThat(resolved.connectionString()).isNull();

        var inline = ConnectionService.resolve(input(null, "mysql://reader:inline@db/sales", null, null));
        assertThat(inline.password()).isEqualTo("inline");
    }

    @Test
    void resolveRequiresADatabaseAndAMatchingType() {
        assertThatThrownBy(() -> ConnectionService.resolve(input(null, "mysql://reader@db:3306", null, null)))
            .hasMessageContaining("database name");
        assertThat(ConnectionService.resolve(input(null, "mysql://reader@db:3306", "sales", null)).database())
            .isEqualTo("sales");
        assertThatThrownBy(() -> ConnectionService.resolve(input(DatabaseType.MONGODB, "mysql://db/sales", null, null)))
            .hasMessageContaining("MySQL connection string");
        assertThatThrownBy(() -> ConnectionService.resolve(input(null, "mysql://db/sales", "other", null)))
            .hasMessageContaining("differs");
    }

    @Test
    void rewritesLoopbackHostsToTheDockerHostAndDropsTheReplicaSet() {
        var local = ConnectionService.forLocalHost(ConnectionService.resolve(input(null,
            "mongodb://127.0.0.1:27017/local_corewatch?replicaSet=rs0&serverSelectionTimeoutMS=5000&connectTimeoutMS=5000",
            null, null)), "host.docker.internal");
        assertThat(local.host()).isEqualTo("host.docker.internal");
        assertThat(local.port()).isEqualTo(27017);
        assertThat(local.database()).isEqualTo("local_corewatch");
        assertThat(local.replicaSet()).isNull();

        var mysql = ConnectionService.forLocalHost(ConnectionService.resolve(input(null, "mysql://reader@localhost:3306/sales",
            null, "pw")), "host.docker.internal");
        assertThat(mysql.host()).isEqualTo("host.docker.internal");
    }

    @Test
    void leavesRemoteHostsAndUnconfiguredInstancesAlone() {
        var remote = ConnectionService.resolve(input(null, "mongodb://db.example.com:27017/sales?replicaSet=rs0", null, null));
        assertThat(ConnectionService.forLocalHost(remote, "host.docker.internal")).isSameAs(remote);
        var loopback = ConnectionService.resolve(input(null, "mongodb://127.0.0.1:27017/sales", null, null));
        assertThat(ConnectionService.forLocalHost(loopback, null).host()).isEqualTo("127.0.0.1");
        var lookalike = ConnectionService.resolve(input(null, "mongodb://127.0.0.1.evil.example:27017/sales", null, null));
        assertThat(ConnectionService.forLocalHost(lookalike, "host.docker.internal")).isSameAs(lookalike);
    }

    private static ConnectionInput input(DatabaseType type, String connectionString, String database, String password) {
        return new ConnectionInput(null, "Sales", type, connectionString, null, null, database, null, password, null,
            null, null, null, null, null, null, null, null, null);
    }
}
