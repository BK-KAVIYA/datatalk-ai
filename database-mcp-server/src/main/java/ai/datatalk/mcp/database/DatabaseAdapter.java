package ai.datatalk.mcp.database;

import ai.datatalk.shared.ConnectionConfig;
import ai.datatalk.shared.QueryResult;
import ai.datatalk.shared.Schema;

import java.util.Map;

interface DatabaseAdapter {
    ConnectionConfig.DatabaseType type();

    Session open(ConnectionConfig config, String secret);

    Map<String, Object> capabilities();

    interface Session extends AutoCloseable {
        void test();

        Schema discover();

        QueryResult execute(ValidatedQuery plan);

        String explain(ValidatedQuery plan);

        @Override
        void close();
    }
}
