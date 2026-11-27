package ai.datatalk.app;

import ai.datatalk.shared.ConnectionConfig.DatabaseType;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Adds the synthetic demo databases (the compose "demo" profile) to a workspace so new users can try DataTalk
 * without submitting credentials. The demo read-only password stays on the server and is stored encrypted like
 * any other connection secret.
 */
@Service
class DemoConnections {
    private final ConnectionService connections;
    private final boolean enabled;
    private final String password;
    private final String user;
    private final String database;
    private final String mysqlHost;
    private final String mysqlTls;
    private final String mongoHost;
    private final String mongoTls;

    DemoConnections(ConnectionService connections,
                    @Value("${DEMO_CONNECTIONS_ENABLED:true}") boolean enabled,
                    @Value("${DEMO_DB_READ_PASSWORD:}") String password,
                    @Value("${DEMO_DB_USER:datatalk_reader}") String user,
                    @Value("${DEMO_DATABASE:sales}") String database,
                    @Value("${DEMO_MYSQL_HOST:demo-mysql}") String mysqlHost,
                    @Value("${DEMO_MYSQL_TLS:REQUIRED}") String mysqlTls,
                    @Value("${DEMO_MONGODB_HOST:demo-mongodb}") String mongoHost,
                    @Value("${DEMO_MONGODB_TLS:DISABLED}") String mongoTls) {
        this.connections = connections;
        this.enabled = enabled && !password.isBlank();
        this.password = password;
        this.user = user;
        this.database = database;
        this.mysqlHost = mysqlHost;
        this.mysqlTls = mysqlTls;
        this.mongoHost = mongoHost;
        this.mongoTls = mongoTls;
    }

    boolean available() {
        return enabled;
    }

    List<ConnectionService.ConnectionView> provision(AuthenticatedUser actor) {
        actor.requireAdmin();
        if (!enabled) {
            throw ApiException.unavailable("DEMO_UNAVAILABLE", "Demo data is not available on this instance.");
        }
        var existing = connections.demoConnections(actor);
        var names = existing.stream().map(ConnectionService.ConnectionView::type).toList();
        var result = new ArrayList<>(existing);
        if (!names.contains(DatabaseType.MYSQL)) {
            result.add(connections.createDemo(actor, input("Demo sales (MySQL)", DatabaseType.MYSQL, mysqlHost, 3306, null, mysqlTls)));
        }
        if (!names.contains(DatabaseType.MONGODB)) {
            result.add(connections.createDemo(actor, input("Demo sales (MongoDB)", DatabaseType.MONGODB, mongoHost, 27017, database, mongoTls)));
        }
        return result;
    }

    private ConnectionService.ConnectionInput input(String name, DatabaseType type, String host, int port, String authDatabase,
                                                    String tls) {
        return new ConnectionService.ConnectionInput(null, name, type, null, host, port, database, user, password, null,
            authDatabase, tls, null, null, null, null, true, null, null);
    }
}
